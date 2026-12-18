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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.morphix.async.Futures;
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
 * if the task takes longer than the delay, it will not cause overlapping executions.
 * <p>
 * Enabling the task will start the task execution on the same thread that called {@link #enable()} and rescheduling
 * will be done on a separate thread managed by the provided {@link ScheduledExecutorService}. If a refresh is already
 * running, enabling permits it to reschedule rather than starting another refresh. Disabling it will stop any future
 * executions and cancel any currently scheduled task. The task also provides a close method to clean up resources when
 * it is no longer needed.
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
	 *
	 * @author Radu Sebastian LAZIN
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
		 * The task is enabled and a refresh owns execution.
		 */
		ENABLED_RUNNING,

		/**
		 * The task is disabled, but its refresh has not finished yet.
		 */
		DISABLED_RUNNING,

		/**
		 * The task is permanently inactive and cannot be enabled again.
		 */
		CLOSED;

		/**
		 * Three low bits encode the five lifecycle states; the remaining bits encode the activation generation.
		 */
		private static final int STATE_BITS = 3;

		/**
		 * Mask for the lifecycle state.
		 */
		private static final long STATE_MASK = (1L << STATE_BITS) - 1;

		/**
		 * Cached enum constants to avoid allocating an array on each state read.
		 */
		private static final State[] VALUES = values();

		/**
		 * Encodes this state together with an activation generation.
		 *
		 * @param generation the activation generation
		 * @return the encoded state
		 */
		long encode(final long generation) {
			return (generation << STATE_BITS) | ordinal();
		}

		/**
		 * Decodes the lifecycle state.
		 *
		 * @param value the encoded state
		 * @return the lifecycle state
		 */
		static State of(final long value) {
			return VALUES[(int) (value & STATE_MASK)];
		}

		/**
		 * Decodes the activation generation.
		 *
		 * @param value the encoded state
		 * @return the activation generation
		 */
		static long generation(final long value) {
			return value >>> STATE_BITS;
		}

		/**
		 * Returns whether this state allows execution or rescheduling.
		 *
		 * @return true if enabled, false otherwise
		 */
		boolean isEnabled() {
			return ENABLED == this || ENABLED_RUNNING == this;
		}

		/**
		 * Returns whether this state is disabled or closed.
		 *
		 * @return true if not enabled, false otherwise
		 */
		boolean isDisabled() {
			return !isEnabled();
		}

		/**
		 * Returns the enabled state, preserving execution ownership, generation and terminal closure.
		 *
		 * @param current the encoded state
		 * @return the resulting encoded state
		 */
		static long enable(final long current) {
			return switch (of(current)) {
				case DISABLED -> ENABLED.encode(generation(current));
				case DISABLED_RUNNING -> ENABLED_RUNNING.encode(generation(current));
				default -> current;
			};
		}

		/**
		 * Returns the disabled state, preserving execution ownership and terminal closure. Advances the generation to
		 * invalidate callbacks belonging to the previous activation.
		 *
		 * @param current the encoded state
		 * @return the resulting encoded state
		 */
		static long disable(final long current) {
			return switch (of(current)) {
				case ENABLED -> DISABLED.encode(generation(current) + 1);
				case ENABLED_RUNNING -> DISABLED_RUNNING.encode(generation(current) + 1);
				default -> current;
			};
		}

		/**
		 * Releases execution ownership, preserving the enabled or disabled lifecycle and current generation.
		 *
		 * @param current the encoded state
		 * @return the resulting encoded state
		 */
		static long finish(final long current) {
			return switch (of(current)) {
				case ENABLED_RUNNING -> ENABLED.encode(generation(current));
				case DISABLED_RUNNING -> DISABLED.encode(generation(current));
				default -> current;
			};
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
	 * Immutable snapshot of the tracked future. Each update uses a distinct snapshot, including when the future is null, so
	 * reference comparisons detect intervening publication and detachment.
	 *
	 * @param future the tracked future, or null when no future is tracked
	 */
	private record ScheduledTask(ScheduledFuture<?> future) {

		/**
		 * Creates a new scheduled task.
		 *
		 * @return a new scheduled task
		 */
		static ScheduledTask create() {
			return new ScheduledTask(null);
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
	 * Retry strategy for task cancellation. Used when trying to cancel the currently scheduled task before scheduling a new
	 * one.
	 */
	private final Retry taskCancelRetry;

	/**
	 * Whether to interrupt the task thread when canceling. This is used in the cancellation logic when trying to cancel the
	 * currently scheduled task before scheduling a new one. Optional, defaults to false (do not interrupt).
	 */
	private final boolean interruptOnCancel;

	/**
	 * Timeout for awaiting termination of the scheduler when closing. This is used in the close method when shutting down
	 * the scheduler if cancellation of the scheduled task fails. Optional, defaults to {@link Default#TERMINATION_TIMEOUT}.
	 */
	private final Duration terminationTimeout;

	/**
	 * Atomic lifecycle state and activation generation. Updating them together prevents an obsolete callback from acquiring
	 * execution ownership after a disable and subsequent enable.
	 */
	private final AtomicLong state = new AtomicLong(State.DISABLED.encode(0));

	/**
	 * Atomic reference to the current scheduling snapshot. Snapshot identity prevents the ABA (A-B-A) publication race.
	 */
	private final AtomicReference<ScheduledTask> scheduledTask = new AtomicReference<>(ScheduledTask.create());

	/**
	 * Thread executing the refresh, used to avoid waiting for its own termination when closing.
	 */
	private Thread runningThread;

	/**
	 * Constructor with builder.
	 *
	 * @param builder the builder
	 */
	private ReschedulingTask(final Builder builder) {
		this.refreshTask = Objects.requireNonNull(builder.refreshTask, "refreshTask must not be null");
		this.nextDelaySupplier = Objects.requireNonNull(builder.nextDelaySupplier, "nextDelaySupplier must not be null");
		this.interruptOnCancel = builder.interruptOnCancel;
		// these will use defaults when null
		this.name = Nullables.nonNullOrDefault(builder.name, () -> "rescheduling-task-" + System.identityHashCode(this));
		this.logger = Nullables.nonNullOrDefault(builder.logger, LoggerAdapter::none);
		this.scheduler = Nullables.nonNullOrDefault(builder.scheduler, () -> ScopedResource.managed(Default.scheduler()));
		this.executionWrapper = Nullables.nonNullOrDefault(builder.executionWrapper, ExecutionWrapper::identity);
		this.minDelay = Nullables.nonNullOrDefault(builder.minDelay, () -> Default.MIN_DELAY);
		if (minDelay.isNegative() || minDelay.isZero()) {
			throw new IllegalArgumentException("minDelay must be positive");
		}
		this.taskCancelRetry = Nullables.nonNullOrDefault(builder.taskCancelRetry, Retry::noRetry);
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
	 * Note: the scheduled task (future) and the scheduler will only be closed if the scheduler is managed by this instance.
	 *
	 * @throws Exception if an error occurs during closing
	 */
	@Override
	public void close() throws Exception {
		state.set(State.CLOSED.encode(0));
		boolean cancelled = cancelScheduledTask();
		scheduler.closeIfManaged(() -> closeRefreshScheduler(cancelled));
	}

	/**
	 * Closes the refresh scheduler by attempting to cancel any currently scheduled task. If cancellation fails, it forces a
	 * shutdown of the scheduler and logs remaining tasks count.
	 * <p>
	 * When called by the refresh itself, shutdown does not wait for termination because the refresh must return before the
	 * scheduler can terminate.
	 *
	 * @param cancelled whether the scheduled task was successfully cancelled
	 */
	@SuppressWarnings("resource")
	private void closeRefreshScheduler(final boolean cancelled) throws InterruptedException {
		ScheduledExecutorService executor = scheduler.unwrap();
		boolean selfClose = Threads.isCurrent(runningThread);
		if (cancelled) {
			if (selfClose) {
				executor.shutdown();
			} else {
				executor.close();
			}
		} else {
			List<Runnable> remaining = executor.shutdownNow();
			logger.warn("[{}] Scheduler closed with {} remaining tasks.", name, remaining.size());
			long timeoutMillis = terminationTimeout.toMillis();
			if (timeoutMillis > 0 && !selfClose) {
				executor.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS);
			}
		}
	}

	/**
	 * Attempts to cancel the currently scheduled task while disabled or closed. Reads the future before checking the state,
	 * so a concurrent enable cannot cause this cancellation to detach a newly published future. If the future changes
	 * before detachment, retries both the future read and the state check.
	 *
	 * @return true if cancellation succeeded or no cancellation was necessary, false if cancellation failed
	 */
	private boolean cancelScheduledTask() {
		ScheduledTask taskToCancel;
		do {
			taskToCancel = scheduledTask.get();
			if (null == taskToCancel.future() || isEnabled()) {
				return true;
			}
		} while (!scheduledTask.compareAndSet(taskToCancel, ScheduledTask.create()));
		return cancel(taskToCancel.future());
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
	 * rescheduling. The callback generation and lifecycle state must both match when claiming execution ownership.
	 *
	 * @param generation the activation generation
	 */
	private void execute(final long generation) {
		long expected = State.ENABLED.encode(generation);
		long previous = state.compareAndExchange(expected, State.ENABLED_RUNNING.encode(generation));
		if (expected != previous) {
			logger.debug(skipExecutionMessage(previous, generation), name);
			return;
		}
		runningThread = Thread.currentThread();
		ScheduledTask tracked = scheduledTask.get();
		try {
			if (ExecutionWrapper.EMPTY != executionWrapper) {
				executionWrapper.execute(refreshTask);
			} else {
				refreshTask.run();
			}
		} catch (Exception e) {
			logger.error("[{}] Error during task execution.", name, e);
		} finally {
			// the refresh has finished, even though its scheduler future is not done yet
			if (null != tracked.future()) {
				scheduledTask.compareAndSet(tracked, ScheduledTask.create());
			}
			runningThread = null;
			State previousState = State.of(state.getAndUpdate(State::finish));
			if (State.ENABLED_RUNNING == previousState) {
				scheduleNext();
			} else {
				logger.debug("[{}] Scheduler is disabled, skipping scheduling next execution.", name);
			}
		}
	}

	/**
	 * Returns a message indicating why the execution was skipped based on the previous state of the task.
	 *
	 * @param previous the previous encoded state of the task
	 * @param generation the callback generation
	 * @return a message indicating why the execution was skipped
	 */
	private static String skipExecutionMessage(final long previous, final long generation) {
		State previousState = State.of(previous);
		if (previousState.isEnabled() && State.generation(previous) != generation) {
			return "[{}] Obsolete callback, skipping execution.";
		}
		return switch (previousState) {
			case CLOSED -> "[{}] Scheduler is closed, skipping execution.";
			case ENABLED_RUNNING -> "[{}] Task is already running, skipping execution.";
			case DISABLED_RUNNING -> "[{}] Scheduler is disabled and task is still running, skipping execution.";
			default -> "[{}] Scheduler is disabled, skipping execution.";
		};
	}

	/**
	 * Schedules the next execution based on the delay provided by the {@link #nextDelaySupplier}.
	 * <p>
	 * Publishes the future only if the observed snapshot is unchanged, so an earlier scheduling operation cannot overwrite
	 * a newer publication even if its future has already been detached.
	 */
	@SuppressWarnings("resource")
	private void scheduleNext() {
		long current = state.get();
		if (State.of(current).isDisabled()) {
			logger.debug("[{}] Scheduler is disabled, skipping scheduling next execution.", name);
			return;
		}
		Duration delay = Comparables.max(nextDelaySupplier.get(), minDelay);
		logger.debug("[{}] Scheduling next execution in {}ms.", name, delay.toMillis());
		ScheduledExecutorService executor = scheduler.unwrap();
		ScheduledTask previous = scheduledTask.get();
		long generation = State.generation(current);
		ScheduledFuture<?> newTask = executor.schedule(() -> execute(generation), delay.toMillis(), TimeUnit.MILLISECONDS);
		if (isDisabled()) {
			logger.debug("[{}] Task was disabled during scheduling. Cancelling immediate orphan.", name);
			cancel(newTask);
			return;
		}
		logger.debug("[{}] Scheduled new task: {}.", name, debugInfo(newTask));
		publishScheduledTask(previous, newTask);
	}

	/**
	 * Publishes the scheduled future if the previously observed snapshot has not changed.
	 *
	 * @param previous the snapshot observed before scheduling
	 * @param newTask the newly scheduled future
	 */
	private void publishScheduledTask(final ScheduledTask previous, final ScheduledFuture<?> newTask) {
		ScheduledTask published = new ScheduledTask(newTask);
		ScheduledTask current = scheduledTask.compareAndExchange(previous, published);
		if (current != previous) {
			if (current.future() != newTask) {
				logger.debug("[{}] Another task was published during scheduling. Cancelling obsolete task.", name);
				cancel(newTask);
			}
			return;
		}
		if (null != previous.future() && previous.future() != newTask) {
			logger.debug("[{}] Replacing previously scheduled task with a new one: cancelling {}.", name, debugInfo(previous.future()));
			cancel(previous.future());
		}
		cancelOrphanedTask(published);
	}

	/**
	 * Detaches and cancels the newly published future if the task was disabled during scheduling.
	 *
	 * @param published the newly published snapshot
	 */
	private void cancelOrphanedTask(final ScheduledTask published) {
		if (isEnabled()) {
			return;
		}
		logger.debug("[{}] Task was disabled during scheduling.", name);
		if (scheduledTask.compareAndSet(published, ScheduledTask.create())) {
			logger.debug("[{}] Cancelling orphaned task.", name);
			cancel(published.future());
		} else {
			logger.debug("[{}] New task was already scheduled, cancelling not needed.", name);
		}
	}

	/**
	 * Starts the self-rescheduling task (if not already running).
	 *
	 * @return true if the task was started, false if it was already enabled
	 * @throws IllegalStateException if the task has been closed
	 */
	public boolean enable() {
		long previousValue = state.getAndUpdate(State::enable);
		State previous = State.of(previousValue);
		if (State.CLOSED == previous) {
			throw new IllegalStateException("Cannot enable a closed rescheduling task");
		}
		if (previous.isEnabled()) {
			return false;
		}
		logger.debug("[{}] Enabling rescheduling task.", name);
		if (State.DISABLED == previous) {
			execute(State.generation(previousValue));
		}
		return true;
	}

	/**
	 * Stops the self-rescheduling task (if running).
	 *
	 * @return true if the task was disabled, false if it was already disabled
	 */
	public boolean disable() {
		State previous = State.of(state.getAndUpdate(State::disable));
		if (previous.isDisabled()) {
			return false;
		}
		logger.debug("[{}] Disabling rescheduling task.", name);
		cancelScheduledTask();
		return true;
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
		return State.of(state.get()).isEnabled();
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
		return isNotDone(scheduledTask.get().future());
	}

	/**
	 * Returns true if there is no pending scheduled execution (the tracked future is null or already done).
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
		return Futures.isDone(task);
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
		 * Retry strategy for task cancellation. Used when trying to cancel the currently scheduled task before scheduling a new
		 * one. Optional, defaults to no retry.
		 */
		private Retry taskCancelRetry;

		/**
		 * Whether to interrupt the task thread when canceling. This is used in the cancellation logic when trying to cancel the
		 * currently scheduled task before scheduling a new one. Optional, defaults to false (do not interrupt).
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
