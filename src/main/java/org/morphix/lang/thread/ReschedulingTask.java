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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
 * executions do not overlap, including across disable/enable cycles.
 * <p>
 * Enabling the task will start the task execution on the same thread that called {@link #enable()} and rescheduling
 * will be done on a separate thread managed by the provided {@link ScheduledExecutorService}. If a refresh is already
 * running, enabling permits it to reschedule instead of starting another refresh. Disabling detaches scheduled work
 * and stops rescheduling while disabled; the running refresh retains ownership until it finishes. The task also provides a close method to clean up
 * resources when it is no longer needed.
 * <p>
 * Whether the task is enabled and whether a scheduler future is still pending are separate concerns. The task may be
 * enabled with no pending future while the initial refresh runs on the thread that called {@link #enable()}, or after a
 * scheduled run has finished and the tracked future reference has been cleared.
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
	 * Lifecycle and execution ownership must be changed atomically.
	 * A non-null scheduled task also serves as the identity of its callback before the future is published.
	 */
	private record Status(State state, boolean running, CompletableFuture<ScheduledFuture<?>> scheduledTask) {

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
	 * Retry strategy for task cancellation. Used when disabling or closing the task.
	 */
	private final Retry taskCancelRetry;

	/**
	 * Whether to interrupt the task thread when canceling. This is used when disabling or closing the task. Optional, defaults to false (do not interrupt).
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
	private final AtomicReference<Status> status = new AtomicReference<>(new Status(State.DISABLED, false, null));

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
	 * The scheduled task is cancelled regardless of ownership; the scheduler is closed only if managed by this instance.
	 *
	 * @throws Exception if an error occurs during closing
	 */
	@Override
	public void close() throws Exception {
		Status previous = stop(State.CLOSED);
		if (null != previous) {
			boolean cancelled = cancelScheduledTask(previous.scheduledTask());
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
	private boolean cancelScheduledTask(final CompletableFuture<ScheduledFuture<?>> scheduledTask) {
		if (null == scheduledTask) {
			return true;
		}
		ScheduledFuture<?> taskToCancel = scheduledTask.getNow(null);
		if (null != taskToCancel) {
			return cancel(taskToCancel);
		}
		// The scheduler may not have returned its future yet. Cancel it when it becomes available.
		scheduledTask.thenAccept(task -> {
			if (null != task) {
				logger.debug("[{}] Task was disabled during scheduling.", name);
				logger.debug("[{}] Cancelling orphaned task.", name);
				cancel(task);
			}
		});
		return true;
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
	private void execute() {
		try {
			if (isDisabled()) {
				logger.debug("[{}] Scheduler is disabled, skipping execution.", name);
				return;
			}
			if (ExecutionWrapper.EMPTY != executionWrapper) {
				executionWrapper.execute(refreshTask);
			} else {
				refreshTask.run();
			}
		} catch (Exception e) {
			logger.error("[{}] Error during task execution.", name, e);
		} finally {
			scheduleNext();
		}
	}

	/**
	 * A scheduled callback may run only if its reservation still owns the pending slot.
	 */
	private void executeScheduled(final CompletableFuture<ScheduledFuture<?>> scheduledTask) {
		for (;;) {
			Status current = status.get();
			if (!current.isEnabled() || current.running() || scheduledTask != current.scheduledTask()) {
				logger.debug("[{}] Scheduler is disabled, skipping execution.", name);
				return;
			}
			if (status.compareAndSet(current, new Status(State.ENABLED, true, scheduledTask))) {
				execute();
				return;
			}
		}
	}

	/**
	 * Schedules the next execution based on the delay provided by the {@link #nextDelaySupplier}.
	 */
	private void scheduleNext() {
		Duration delay = null;
		for (;;) {
			Status current = status.get();
			if (!current.running()) {
				return;
			}
			if (!current.isEnabled()) {
				if (status.compareAndSet(current, new Status(current.state(), false, null))) {
					logger.debug("[{}] Scheduler is disabled, skipping scheduling next execution.", name);
					return;
				}
			} else {
				if (null == delay) {
					try {
						delay = Comparables.max(nextDelaySupplier.get(), minDelay);
					} catch (RuntimeException | Error e) {
						releaseRunning();
						throw e;
					}
				}
				CompletableFuture<ScheduledFuture<?>> next = new CompletableFuture<>();
				if (status.compareAndSet(current, new Status(State.ENABLED, false, next))) {
					submit(next, delay);
					return;
				}
			}
		}
	}

	/**
	 * Releases running ownership when calculating the next delay fails.
	 */
	private void releaseRunning() {
		status.updateAndGet(current -> new Status(current.state(), false, null));
	}

	/**
	 * Publishes the future to its own reservation, even if a callback or cancellation won the race.
	 */
	@SuppressWarnings("resource")
	private void submit(final CompletableFuture<ScheduledFuture<?>> scheduledTask, final Duration delay) {
		try {
			logger.debug("[{}] Scheduling next execution in {}ms.", name, delay.toMillis());
			ScheduledFuture<?> future = scheduler.unwrap().schedule(
					() -> executeScheduled(scheduledTask), delay.toMillis(), TimeUnit.MILLISECONDS);
			try {
				logger.debug("[{}] Scheduled new task: {}.", name, debugInfo(future));
			} finally {
				scheduledTask.complete(future);
			}
		} catch (RuntimeException | Error e) {
			status.updateAndGet(current -> !current.running() && scheduledTask == current.scheduledTask()
					? new Status(current.state(), false, null) : current);
			scheduledTask.complete(null);
			throw e;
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
			if (status.compareAndSet(current, new Status(State.ENABLED, true, current.scheduledTask()))) {
				logger.debug("[{}] Enabling rescheduling task.", name);
				if (!current.running()) {
					execute();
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
		cancelScheduledTask(previous.scheduledTask());
		return true;
	}

	/**
	 * Detaches the scheduled future without releasing ownership of a running refresh.
	 */
	private Status stop(final State target) {
		for (;;) {
			Status current = status.get();
			if (State.CLOSED == current.state() || target == current.state()) {
				return null;
			}
			if (status.compareAndSet(current, new Status(target, current.running(), null))) {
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
		CompletableFuture<ScheduledFuture<?>> scheduledTask = status.get().scheduledTask();
		return null != scheduledTask && isNotDone(scheduledTask.getNow(null));
	}

	/**
	 * Returns true if there is no pending scheduled execution (no unfinished published scheduler future).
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
		 * Retry strategy for task cancellation. Used when disabling or closing the task. Optional, defaults to no retry.
		 */
		private Retry taskCancelRetry;

		/**
		 * Whether to interrupt the task thread when canceling. This is used when disabling or closing the task. Optional, defaults to false (do not interrupt).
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
