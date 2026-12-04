/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package org.morphix.lang.thread;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.morphix.lang.Comparables;
import org.morphix.lang.Messages;
import org.morphix.lang.Nullables;
import org.morphix.lang.function.ExecutionWrapper;
import org.morphix.lang.function.LoggerAdapter;
import org.morphix.lang.resource.ScopedResource;
import org.morphix.lang.retry.Retry;
import org.morphix.reflection.Constructors;

/**
 * A reusable component that allows a task to reschedule itself based on a dynamic delay. The task will execute a
 * provided {@link Runnable} and then reschedule itself using a delay supplied by a {@link Supplier}.
 * <p>
 * The task can be enabled or disabled, and it will manage its own scheduling and cancellation to ensure that only one
 * instance of the task is scheduled at any time. The scheduling is done after the current task execution finishes, so
 * executions never overlap, including across disable/enable cycles. An enable during a running refresh allows that
 * refresh to schedule its successor rather than starting another refresh.
 * <p>
 * Enabling the task will start the task execution on the same thread that called {@link #enable()} and rescheduling
 * will be done on a separate thread managed by the provided {@link ScheduledExecutorService}. This immediate execution
 * occurs only when idle. Disabling detaches pending work and prevents rescheduling while disabled; a running refresh
 * retains ownership until it finishes. Cancellation can interrupt it only if explicitly configured. The task also provides a close method to clean up
 * resources when it is no longer needed.
 * <p>
 * Whether the task is enabled and whether a scheduler future is still pending are separate concerns. The task may be
 * enabled with no pending future while the initial refresh runs on the thread that called {@link #enable()}, or after a
 * submission is in progress before its future has been published.
 * <p>
 * Useful for token refreshers, cache refreshers, heart-beat mechanisms, etc.
 *
 * @author Radu Sebastian LAZIN
 */
public class ReschedulingTask implements AutoCloseable {

	/**
	 * Lifecycle states. A closed task cannot be enabled again.
	 */
	private enum State {

		/**
		 * The task is inactive and can be enabled.
		 */
		DISABLED,

		/**
		 * The task is active and can execute and reschedule itself. Does not imply a pending scheduled future.
		 */
		ENABLED,

		/**
		 * The task is permanently inactive and cannot be enabled again.
		 */
		CLOSED
	}

	/**
	 * Execution ownership: an idle task has no execution, a pending execution has not started,
	 * and a running execution owns the refresh until it finishes.
	 */
	private enum Phase {
		IDLE,
		PENDING,
		RUNNING
	}

	/**
	 * One invocation and its executor handle. Cancellation may be requested before the handle is published.
	 */
	private static final class Execution {

		private final AtomicReference<ScheduledFuture<?>> future = new AtomicReference<>();
		private volatile boolean cancellationRequested;
	}

	/**
	 * Lifecycle and execution ownership change together in a single atomic transition.
	 */
	private record Status(State state, Phase phase, Execution execution) {

		private static Status idle(final State state) {
			return new Status(state, Phase.IDLE, null);
		}

		private Status withState(final State nextState) {
			return new Status(nextState, phase, execution);
		}

		private boolean isRunning() {
			return Phase.RUNNING == phase;
		}

		private boolean isEnabled() {
			return State.ENABLED == state;
		}
	}

	/**
	 * Name space class for default values. Other defaults which are not constants:
	 * <ul>
	 * <li>The logger defaults to {@link LoggerAdapter#none()}</li>
	 * <li>The execution wrapper defaults to {@link ExecutionWrapper#identity()}</li>
	 * <li>The task cancellation retry strategy defaults to {@link Retry#noRetry()}</li>
	 * </ul>
	 *
	 * @author Radu Sebastian LAZIN
	 */
	public static class Default {

		/**
		 * Default minimum delay between executions - 500 milliseconds (safeguard against negative/zero delays).
		 */
		public static final Duration MIN_DELAY = Duration.ofMillis(500);

		/**
		 * Default behavior for task cancellation - do not interrupt running tasks.
		 */
		public static final boolean INTERRUPT_ON_CANCEL = false;

		/**
		 * Default timeout for awaiting termination of the scheduler when closing. Optional, defaults to 0 seconds.
		 * <p>
		 * This is used in the close method when shutting down the scheduler if cancellation of the scheduled task fails. The
		 * scheduler will be shutdown immediately and the caller will not wait for the termination of the scheduler. This is
		 * because the rescheduling task is expected to be closed when the application is shutting down, and waiting for the
		 * termination of the scheduler could delay the shutdown process.
		 * <p>
		 * If a different behavior is desired, the {@link ReschedulingTask.Builder#terminationTimeout(Duration)} property can be
		 * set to a different value.
		 */
		public static final Duration TERMINATION_TIMEOUT = Duration.ZERO;

		/**
		 * Returns a default scheduler instance using virtual threads. This is a good default for most use cases, as it allows
		 * for efficient scheduling of tasks without blocking threads.
		 *
		 * @return a new instance of {@link ScheduledExecutorService} using virtual threads
		 */
		public static ScheduledExecutorService scheduler() {
			return Executors.newScheduledThreadPool(0, Thread.ofVirtual().factory());
		}

		/**
		 * Hide constructor.
		 */
		private Default() {
			throw Constructors.unsupportedOperationException();
		}
	}

	/**
	 * Name of the task, used for logging and identification.
	 */
	private final String name;

	/**
	 * Logger for logging task events and errors.
	 */
	private final LoggerAdapter logger;

	/**
	 * Scheduler for executing the task. The task will manage its own scheduling and cancellation.
	 */
	private final ScopedResource<ScheduledExecutorService> scheduler;

	/**
	 * The task to be executed and rescheduled.
	 */
	private final Runnable refreshTask;

	/**
	 * The execution wrapper for the refresh task.
	 * <p>
	 * This allows for additional behavior to be added around the execution of the refresh task, such as logging, error
	 * handling, metrics, etc. and defaults to a simple wrapper that just runs the task. We use {@link Void} since the
	 * refresh task is a {@link Runnable} that does not produce a result.
	 */
	private final ExecutionWrapper<Void> executionWrapper;

	/**
	 * Supplier that provides the delay until the next execution after each run. The delay is recalculated after each
	 * execution.
	 */
	private final Supplier<Duration> nextDelaySupplier;

	/**
	 * Minimum allowed delay between executions. This is a safeguard against negative or zero delays that could cause rapid
	 * rescheduling.
	 */
	private final Duration minDelay;

	/**
	 * Retry strategy for task cancellation. Used when cancelling an execution during disabling or closing.
	 */
	private final Retry taskCancelRetry;

	/**
	 * Whether to interrupt the task thread when canceling. This is used when cancelling an execution during disabling or closing. Optional, defaults to false (do not interrupt).
	 */
	private final boolean interruptOnCancel;

	/**
	 * Timeout for awaiting termination of the scheduler when closing. This is used in the close method when shutting down
	 * the scheduler if cancellation of the scheduled task fails. Optional, defaults to {@link Default#TERMINATION_TIMEOUT}.
	 */
	private final Duration terminationTimeout;

	/**
	 * Atomic lifecycle state. Only enabled tasks execute or reschedule themselves, and closing is permanent.
	 */
	private final AtomicReference<Status> status = new AtomicReference<>(Status.idle(State.DISABLED));

	/**
	 * Constructor with builder.
	 *
	 * @param builder the builder
	 */
	private ReschedulingTask(final Builder builder) {
		this.refreshTask = Objects.requireNonNull(builder.refreshTask, "refreshTask must not be null");
		this.nextDelaySupplier = Objects.requireNonNull(builder.nextDelaySupplier, "nextDelaySupplier must not be null");

		this.name = Nullables.nonNullOrDefault(builder.name, () -> "rescheduling-task-" + System.identityHashCode(this));
		this.logger = Nullables.nonNullOrDefault(builder.logger, LoggerAdapter::none);

		this.scheduler = Nullables.nonNullOrDefault(builder.scheduler, () -> ScopedResource.managed(Default.scheduler()));
		this.executionWrapper = Nullables.nonNullOrDefault(builder.executionWrapper, ExecutionWrapper::identity);

		this.minDelay = Nullables.nonNullOrDefault(builder.minDelay, () -> Default.MIN_DELAY);
		if (minDelay.isNegative() || minDelay.isZero()) {
			throw new IllegalArgumentException("minDelay must be positive");
		}
		this.taskCancelRetry = Nullables.nonNullOrDefault(builder.taskCancelRetry, Retry::noRetry);
		this.interruptOnCancel = builder.interruptOnCancel;
		this.terminationTimeout = Nullables.nonNullOrDefault(builder.terminationTimeout, () -> Default.TERMINATION_TIMEOUT);
		if (terminationTimeout.isNegative()) {
			throw new IllegalArgumentException("terminationTimeout must be greater than or equal to zero");
		}
	}

	/**
	 * Creates a new builder for {@link ReschedulingTask}.
	 *
	 * @return the builder
	 */
	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Returns the name of the task.
	 *
	 * @return the name
	 */
	public String getName() {
		return name;
	}

	/**
	 * Permanently closes the task, ensuring that any scheduled executions are cancelled and resources are released.
	 * <p>
	 * The scheduled future is cancelled regardless of ownership; the scheduler is closed only if managed by this instance.
	 *
	 * @throws Exception if an error occurs during closing
	 */
	@Override
	public void close() throws Exception {
		Status previous = stop(State.CLOSED);
		if (null != previous) {
			boolean cancelled = cancelScheduledTask(previous.execution());
			scheduler.closeIfManaged(() -> closeRefreshScheduler(cancelled));
		}
	}

	/**
	 * Closes the refresh scheduler by attempting to cancel any currently scheduled task. If cancellation fails, it forces a
	 * shutdown of the scheduler and logs remaining tasks count.
	 *
	 * @param cancelled whether the scheduled task was successfully cancelled
	 */
	@SuppressWarnings("resource")
	private void closeRefreshScheduler(final boolean cancelled) throws InterruptedException {
		ScheduledExecutorService executor = scheduler.unwrap();
		if (cancelled) {
			executor.close();
		} else {
			List<Runnable> remaining = executor.shutdownNow();
			logger.warn("[{}] Scheduler closed with {} remaining tasks.", name, remaining.size());
			long timeoutMillis = terminationTimeout.toMillis();
			if (timeoutMillis > 0) {
				executor.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS);
			}
		}
	}

	/**
	 * Attempts to cancel the currently scheduled task, if any. It uses the provided retry strategy to handle cancellation
	 * failures. If there is no task to cancel or if the task is already done, it returns true. Otherwise, it returns the
	 * result of the cancellation attempt.
	 *
	 * @return true if the task was successfully cancelled or there was no task to cancel, false if cancellation failed
	 */
	private boolean cancelScheduledTask(final Execution execution) {
		if (null == execution) {
			return true;
		}
		execution.cancellationRequested = true;
		ScheduledFuture<?> taskToCancel = execution.future.getAndSet(null);
		return null == taskToCancel || cancel(taskToCancel);
	}

	/**
	 * Attempts to cancel the given scheduled task if it is not null and not already done. Uses the provided retry strategy
	 * to handle transient cancellation failures.
	 *
	 * @param task the task to cancel
	 * @return true if the task was successfully cancelled or was already done, false if cancellation failed
	 */
	private boolean cancel(final ScheduledFuture<?> task) {
		logger.debug("[{}] Called cancel scheduled task: {}.", name, debugInfo(task));
		if (isDone(task)) {
			return true;
		}
		logger.debug("[{}] Attempting to cancel scheduled task: {}.", name, debugInfo(task));
		return taskCancelRetry.until(() -> task.cancel(interruptOnCancel), Boolean::booleanValue);
	}

	/**
	 * Executes the refresh task and schedules the next execution. If the task is disabled, it will skip execution and
	 * rescheduling.
	 */
	private void execute(final Execution execution) {
		if (!claimExecution(execution)) {
			logger.debug("[{}] Scheduler is disabled or execution is obsolete, skipping execution.", name);
			return;
		}
		runRefresh(execution);
	}

	/**
	 * Claims a pending execution before invoking user code. A cancelled callback cannot claim
	 * a new execution, even if the task has been enabled again.
	 */
	private boolean claimExecution(final Execution execution) {
		for (;;) {
			Status current = status.get();
			if (!current.isEnabled() || Phase.PENDING != current.phase() || execution != current.execution()) {
				return false;
			}
			Status running = new Status(State.ENABLED, Phase.RUNNING, execution);
			if (status.compareAndSet(current, running)) {
				return true;
			}
		}
	}

	/**
	 * Runs an execution that already owns the running state.
	 */
	private void runRefresh(final Execution execution) {
		try {
			if (ExecutionWrapper.EMPTY != executionWrapper) {
				executionWrapper.execute(refreshTask);
			} else {
				refreshTask.run();
			}
		} catch (Exception e) {
			logger.error("[{}] Error during task execution.", name, e);
		} finally {
			scheduleNext(execution);
		}
	}

	/**
	 * Schedules the next execution based on the delay provided by the {@link #nextDelaySupplier}.
	 */
	private void scheduleNext(final Execution previous) {
		Execution next = new Execution();
		Duration delay = null;
		for (;;) {
			Status current = status.get();
			if (previous != current.execution() || !current.isRunning()) {
				return;
			}
			if (!current.isEnabled()) {
				if (status.compareAndSet(current, Status.idle(current.state()))) {
					logger.debug("[{}] Scheduler is disabled, skipping scheduling next execution.", name);
					return;
				}
			} else {
				if (null == delay) {
					try {
						delay = Comparables.max(nextDelaySupplier.get(), minDelay);
					} catch (RuntimeException | Error e) {
						releaseExecution(previous);
						throw e;
					}
				}
				Status pending = new Status(State.ENABLED, Phase.PENDING, next);
				if (status.compareAndSet(current, pending)) {
					submit(next, delay);
					return;
				}
			}
		}
	}

	/**
	 * Releases an execution after a failure to calculate a delay or submit a callback.
	 */
	private void releaseExecution(final Execution execution) {
		for (;;) {
			Status current = status.get();
			if (execution != current.execution()
					|| status.compareAndSet(current, Status.idle(current.state()))) {
				return;
			}
		}
	}

	/**
	 * Submits an already reserved execution and publishes its handle to that execution only.
	 */
	@SuppressWarnings("resource")
	private void submit(final Execution execution, final Duration delay) {
		if (execution.cancellationRequested) {
			return;
		}
		logger.debug("[{}] Scheduling next execution in {}ms.", name, delay.toMillis());
		ScheduledFuture<?> future;
		try {
			future = scheduler.unwrap().schedule(() -> execute(execution), delay.toMillis(), TimeUnit.MILLISECONDS);
		} catch (RejectedExecutionException e) {
			releaseExecution(execution);
			if (!execution.cancellationRequested) {
				throw e;
			}
			return;
		} catch (RuntimeException | Error e) {
			releaseExecution(execution);
			throw e;
		}
		logger.debug("[{}] Scheduled new task: {}.", name, debugInfo(future));
		execution.future.set(future);
		if (execution.cancellationRequested) {
			logger.debug("[{}] Task was disabled during scheduling.", name);
			ScheduledFuture<?> orphan = execution.future.getAndSet(null);
			if (null != orphan) {
				logger.debug("[{}] Cancelling orphaned task.", name);
				cancel(orphan);
			}
		}
	}

	/**
	 * Starts the self-rescheduling task (if not already running).
	 *
	 * @return true if the task was started, false if it was already enabled
	 * @throws IllegalStateException if the task has been closed
	 */
	public boolean enable() {
		for (;;) {
			Status current = status.get();
			if (State.CLOSED == current.state()) {
				throw new IllegalStateException("Cannot enable a closed rescheduling task");
			}
			if (current.isEnabled()) {
				return false;
			}
			Execution execution = current.isRunning() ? current.execution() : new Execution();
			Status enabled = new Status(State.ENABLED, Phase.RUNNING, execution);
			if (status.compareAndSet(current, enabled)) {
				logger.debug("[{}] Enabling rescheduling task.", name);
				if (!current.isRunning()) {
					runRefresh(execution);
				}
				return true;
			}
		}
	}

	/**
	 * Stops the self-rescheduling task (if running).
	 *
	 * @return true if the task was disabled, false if it was already disabled
	 */
	public boolean disable() {
		Status previous = stop(State.DISABLED);
		if (null == previous) {
			return false;
		}
		logger.debug("[{}] Disabling rescheduling task.", name);
		cancelScheduledTask(previous.execution());
		return true;
	}

	/**
	 * Changes the lifecycle without releasing an execution that is still running.
	 * Pending work is detached before cancellation, so it can no longer claim the running state.
	 */
	private Status stop(final State target) {
		for (;;) {
			Status current = status.get();
			if (State.CLOSED == current.state() || target == current.state()) {
				return null;
			}
			Status stopped = current.isRunning() ? current.withState(target) : Status.idle(target);
			if (status.compareAndSet(current, stopped)) {
				return current;
			}
		}
	}

	/**
	 * Utility method to log task information (hash code and state) for debugging purposes.
	 *
	 * @param task the task to log information about
	 * @return a string with the task's hash code and state
	 */
	protected String debugInfo(final ScheduledFuture<?> task) {
		if (logger.isDisabled(LoggerAdapter.LoggingLevel.DEBUG)) {
			return "N/A";
		}
		return Messages.message("hashCode:[{}], state:[{}]",
				Nullables.apply(task, Object::hashCode), Nullables.apply(task, Future::state));
	}

	/**
	 * Returns true if the task is currently enabled, false otherwise.
	 *
	 * @return true if enabled, false if disabled
	 */
	public boolean isEnabled() {
		return status.get().isEnabled();
	}

	/**
	 * Returns true if the task is currently disabled, false otherwise.
	 *
	 * @return true if disabled, false if enabled
	 */
	public boolean isDisabled() {
		return !isEnabled();
	}

	/**
	 * Returns true if there is a currently scheduled task that has not yet completed, false otherwise.
	 *
	 * @return true if a task is scheduled and not done, false otherwise
	 */
	public boolean isScheduled() {
		Status current = status.get();
		return current.isEnabled() && null != current.execution() && isNotDone(current.execution().future.get());
	}

	/**
	 * Returns true if there is no pending scheduled execution (no unfinished published scheduler future for the enabled task).
	 *
	 * @return true if not scheduled, false if a future is still pending
	 * @see #isScheduled()
	 */
	public boolean isNotScheduled() {
		return !isScheduled();
	}

	/**
	 * Returns true if the given task is currently scheduled (not null and not done), false otherwise.
	 *
	 * @param task the task to check
	 * @return true if the task is scheduled, false if it is null or already done
	 */
	public static boolean isNotDone(final ScheduledFuture<?> task) {
		return !isDone(task);
	}

	/**
	 * Returns true if the given task is not currently scheduled (null or already done), false otherwise.
	 *
	 * @param task the task to check
	 * @return true if the task is not scheduled, false if it is scheduled and not done
	 */
	public static boolean isDone(final ScheduledFuture<?> task) {
		return null == task || task.isDone();
	}

	/**
	 * Returns the logger used by this task.
	 *
	 * @return the logger
	 */
	protected LoggerAdapter getLogger() {
		return logger;
	}

	/**
	 * Returns the scheduler used for executing the task.
	 *
	 * @return the scheduler
	 */
	protected ScopedResource<ScheduledExecutorService> getScheduler() {
		return scheduler;
	}

	/**
	 * Returns the refresh task that is executed and rescheduled.
	 *
	 * @return the refresh task
	 */
	protected Runnable getRefreshTask() {
		return refreshTask;
	}

	/**
	 * Returns the execution wrapper for the refresh task. This allows for additional behavior to be added around the
	 * execution of the refresh task, such as logging, error handling, metrics, etc.
	 *
	 * @return the execution wrapper
	 */
	protected ExecutionWrapper<Void> getExecutionWrapper() {
		return executionWrapper;
	}

	/**
	 * Returns the supplier that provides the delay until the next execution after each run.
	 *
	 * @return the next delay supplier
	 */
	protected Supplier<Duration> getNextDelaySupplier() {
		return nextDelaySupplier;
	}

	/**
	 * Returns the delay until the next execution after each run by invoking the {@link #nextDelaySupplier}.
	 *
	 * @return the next delay
	 */
	protected Duration getNextDelay() {
		return getNextDelaySupplier().get();
	}

	/**
	 * Returns the minimum allowed delay between executions.
	 *
	 * @return the minimum delay
	 */
	protected Duration getMinDelay() {
		return minDelay;
	}

	/**
	 * Returns the retry strategy used for task cancellation.
	 *
	 * @return the task cancellation retry strategy
	 */
	protected Retry getTaskCancelRetry() {
		return taskCancelRetry;
	}

	/**
	 * Returns whether to interrupt the task thread when canceling.
	 *
	 * @return true if the task should be interrupted on cancel, false otherwise
	 */
	protected boolean isInterruptOnCancel() {
		return interruptOnCancel;
	}

	/**
	 * Returns the timeout for awaiting termination of the scheduler when closing. This is used in the close method when
	 * shutting down the scheduler if cancellation of the scheduled task fails.
	 *
	 * @return the termination await timeout
	 */
	protected Duration getTerminationTimeout() {
		return terminationTimeout;
	}

	/**
	 * Builder for {@link ReschedulingTask}.
	 *
	 * @author Radu Sebastian LAZIN
	 */
	public static class Builder {

		/**
		 * Name of the task, used for logging and identification. Must not be null.
		 */
		private String name;

		/**
		 * Scheduler for executing the task. The task will manage its own scheduling and cancellation. Must not be null.
		 */
		private ScopedResource<ScheduledExecutorService> scheduler;

		/**
		 * The task to be executed and rescheduled. Must not be null.
		 */
		private Runnable refreshTask;

		/**
		 * The execution wrapper for the refresh task. This allows for additional behavior to be added around the execution of
		 * the refresh task, such as logging, error handling, metrics, etc. Optional, defaults to a simple wrapper that just
		 * runs the task. We use {@link Void} since the refresh task is a {@link Runnable} that does not produce a result.
		 */
		private ExecutionWrapper<Void> executionWrapper;

		/**
		 * Supplier that provides the delay until the next execution after each run. The delay is recalculated after each
		 * execution. Must not be null.
		 */
		private Supplier<Duration> nextDelaySupplier;

		/**
		 * Minimum allowed delay between executions. This is a safeguard against negative or zero delays that could cause rapid
		 * rescheduling. Optional, defaults to {@link Default#MIN_DELAY}.
		 */
		private Duration minDelay;

		/**
		 * Retry strategy for task cancellation. Used when cancelling an execution during disabling or closing. Optional, defaults to no retry.
		 */
		private Retry taskCancelRetry;

		/**
		 * Whether to interrupt the task thread when canceling. This is used when cancelling an execution during disabling or closing. Optional, defaults to false (do not interrupt).
		 */
		private boolean interruptOnCancel = Default.INTERRUPT_ON_CANCEL;

		/**
		 * Timeout for awaiting termination of the scheduler when closing. This is used in the close method when shutting down
		 * the scheduler if cancellation of the scheduled task fails. Optional, defaults to {@link Default#TERMINATION_TIMEOUT}.
		 */
		private Duration terminationTimeout;

		/**
		 * Logger for logging task events and errors. Optional, defaults to no-op logger.
		 */
		private LoggerAdapter logger;

		/**
		 * Hide constructor to enforce usage of builder pattern.
		 */
		private Builder() {
			// empty
		}

		/**
		 * Builds the {@link ReschedulingTask} instance with the provided configuration.
		 *
		 * @return a new instance of {@link ReschedulingTask}
		 */
		public ReschedulingTask build() {
			return new ReschedulingTask(this);
		}

		/**
		 * Sets the name of the task.
		 *
		 * @param name the name of the task, must not be null
		 * @return this builder for chaining
		 */
		public Builder name(final String name) {
			this.name = Objects.requireNonNull(name, "name must not be null");
			return this;
		}

		/**
		 * Sets the scheduler for executing the task.
		 *
		 * @param scheduler the scheduler, must not be null
		 * @return this builder for chaining
		 */
		public Builder scheduler(final ScopedResource<ScheduledExecutorService> scheduler) {
			this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
			return this;
		}

		/**
		 * Sets the task to be executed and rescheduled.
		 *
		 * @param refreshTask the task to execute, must not be null
		 * @return this builder for chaining
		 */
		public Builder task(final Runnable refreshTask) {
			this.refreshTask = Objects.requireNonNull(refreshTask, "refreshTask must not be null");
			return this;
		}

		/**
		 * Sets the execution wrapper for the refresh task. This allows for additional behavior to be added around the execution
		 * of the refresh task, such as logging, error handling, metrics, etc. Optional, defaults to a simple wrapper that just
		 * runs the task. We use {@link Void} since the refresh task is a {@link Runnable} that does not produce a result.
		 *
		 * @param executionWrapper the execution wrapper, optional, defaults to a simple wrapper that just runs the task
		 * @return this builder for chaining
		 */
		public Builder executionWrapper(final ExecutionWrapper<Void> executionWrapper) {
			this.executionWrapper = executionWrapper;
			return this;
		}

		/**
		 * Alias for {@link #executionWrapper(ExecutionWrapper)} for better readability when wrapping a runnable task.
		 *
		 * @param wrapper the execution wrapper, optional, defaults to a simple wrapper that just runs the task
		 * @return this builder for chaining
		 */
		public Builder wrap(final ExecutionWrapper<Void> wrapper) {
			return executionWrapper(wrapper);
		}

		/**
		 * Sets the supplier that provides the delay until the next execution after each run.
		 *
		 * @param nextDelaySupplier the supplier for next delay, must not be null
		 * @return this builder for chaining
		 */
		public Builder nextDelay(final Supplier<Duration> nextDelaySupplier) {
			this.nextDelaySupplier = Objects.requireNonNull(nextDelaySupplier, "nextDelaySupplier must not be null");
			return this;
		}

		/**
		 * Sets a fixed delay for the next execution after each run.
		 *
		 * @param fixedDelay the fixed delay, optional; if null, {@link #minDelay(Duration)} is applied
		 * @return this builder for chaining
		 */
		public Builder nextDelay(final Duration fixedDelay) {
			return nextDelay(() -> fixedDelay);
		}

		/**
		 * Sets the retry strategy for task cancellation.
		 *
		 * @param taskCancelRetry the retry strategy for task cancellation, optional, defaults to no retry
		 * @return this builder for chaining
		 */
		public Builder taskCancelRetry(final Retry taskCancelRetry) {
			this.taskCancelRetry = taskCancelRetry;
			return this;
		}

		/**
		 * Minimum allowed delay between executions (safeguard against negative/zero delays).
		 *
		 * @param minDelay the minimum delay, optional, defaults to {@link Default#MIN_DELAY}
		 * @return this builder for chaining
		 */
		public Builder minDelay(final Duration minDelay) {
			this.minDelay = minDelay;
			return this;
		}

		/**
		 * Sets whether to interrupt the task thread when canceling.
		 *
		 * @param interruptOnCancel whether to interrupt on cancel, optional, defaults to false (do not interrupt)
		 * @return this builder for chaining
		 */
		public Builder interruptOnCancel(final boolean interruptOnCancel) {
			this.interruptOnCancel = interruptOnCancel;
			return this;
		}

		/**
		 * Sets the timeout for awaiting termination of the scheduler when closing. This is used in the close method when
		 * shutting down the scheduler if cancellation of the scheduled task fails.
		 *
		 * @param terminationTimeout the termination await timeout, optional, defaults to {@link Default#TERMINATION_TIMEOUT}
		 * @return this builder for chaining
		 */
		public Builder terminationTimeout(final Duration terminationTimeout) {
			this.terminationTimeout = terminationTimeout;
			return this;
		}

		/**
		 * Sets the logger for logging task events and errors.
		 *
		 * @param logger the logger, optional, defaults to no-op logger
		 * @return this builder for chaining
		 */
		public Builder logger(final LoggerAdapter logger) {
			this.logger = logger;
			return this;
		}
	}
}
