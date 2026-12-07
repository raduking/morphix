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
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import org.morphix.async.Futures;
import org.morphix.lang.Nullables;
import org.morphix.lang.function.LoggerAdapter;
import org.morphix.lang.resource.ScopedResource;
import org.morphix.lang.retry.Retry;
import org.morphix.reflection.Constructors;

/**
 * Manages the lifecycle and sequential execution of tasks.
 * <p>
 * An executor starts disabled. Closing is permanent. Disabling or closing does not release ownership of a running task:
 * ownership is released only when the task returns or throws.
 * <p>
 * Public task submissions are executed by the supplied scheduler. The scheduler retains only the latest waiting task,
 * which executes when its delay has elapsed and the running task has completed. Disabling, closing or a task failure
 * discards pending work. Interruption on disable or close is optional and cooperative. The executor does not clear a
 * thread's interrupted status.
 *
 * @author Radu Sebastian LAZIN
 */
public class SequentialTaskScheduler implements Executor, Lockable, AutoCloseable {

	/**
	 * Executor lifecycle.
	 */
	private enum State {

		/**
		 * Executor is disabled, no tasks will be accepted.
		 */
		DISABLED,

		/**
		 * Executor is enabled.
		 */
		ENABLED,

		/**
		 * Executor is closed, this is a final state.
		 */
		CLOSED
	}

	/**
	 * Name space class for default values. The task cancellation retry strategy defaults to {@link Retry#noRetry()}.
	 *
	 * @author Radu Sebastian LAZIN
	 */
	public static class Default {

		/**
		 * Default behavior for task cancellation - do not interrupt running tasks.
		 */
		public static final boolean INTERRUPT_ON_CANCEL = false;

		/**
		 * Hide constructor.
		 */
		private Default() {
			throw Constructors.unsupportedOperationException();
		}
	}

	/**
	 * The scoped scheduler used for all task execution.
	 */
	private final ScopedResource<ScheduledExecutorService> scheduler;

	/**
	 * Whether to interrupt the running task on disable or close.
	 */
	private final boolean interruptOnCancel;

	/**
	 * Retry policy for canceling a detached scheduled task.
	 */
	private final Retry taskCancelRetry;

	/**
	 * Optional wait after forced scheduler shutdown.
	 */
	private final Duration terminationTimeout;

	/**
	 * Logger for scheduler lifecycle events.
	 */
	private final LoggerAdapter logger;

	/**
	 * Guards lifecycle and execution ownership. Never held while running a task.
	 */
	private final ReentrantLock lock = new ReentrantLock();

	/**
	 * The current lifecycle state, guarded by {@link #lock}.
	 */
	private State state = State.DISABLED;

	/**
	 * The future of the next task, while its delay has not been processed, guarded by {@link #lock}.
	 */
	private ScheduledFuture<?> scheduledTask;

	/**
	 * Identifies the current scheduled submission, guarded by {@link #lock}.
	 */
	private Submission submission;

	/**
	 * The next sequential task to execute, guarded by {@link #lock}.
	 */
	private Runnable nextTask;

	/**
	 * The thread owning execution, guarded by {@link #lock}.
	 */
	private Thread runningThread;

	/**
	 * Constructor with builder.
	 *
	 * @param builder the builder
	 */
	private SequentialTaskScheduler(final Builder builder) {
		this.scheduler = Objects.requireNonNull(builder.scheduler, "scheduler must not be null");
		this.interruptOnCancel = builder.interruptOnCancel;
		this.taskCancelRetry = Nullables.nonNullOrDefault(builder.taskCancelRetry, Retry::noRetry);
		this.terminationTimeout = builder.terminationTimeout;
		this.logger = Nullables.nonNullOrDefault(builder.logger, LoggerAdapter::none);
	}

	/**
	 * Creates a new builder for {@link SequentialTaskScheduler}.
	 *
	 * @return the builder
	 */
	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Enables execution without starting a task.
	 *
	 * @return true if newly enabled
	 * @throws IllegalStateException if closed
	 */
	public boolean enable() {
		return locked(this::unsafeEnable);
	}

	/**
	 * Enables execution without starting a task. This method is not thread safe and should be always be called while
	 * holding the lock.
	 *
	 * @return true if newly enabled
	 * @throws IllegalStateException if closed
	 */
	private boolean unsafeEnable() {
		if (State.CLOSED == state) {
			throw new IllegalStateException("Cannot enable a closed managed task executor");
		}
		if (State.ENABLED == state) {
			return false;
		}
		state = State.ENABLED;
		return true;
	}

	/**
	 * Enables execution and atomically claims the initial task on the calling thread when idle. If an earlier activation is
	 * still running, retains a continuation to run after it finishes. Its normal next submission may replace the
	 * continuation.
	 *
	 * @param initialTask the task to execute when idle
	 * @param continuation the task to execute when the previous owner releases execution
	 * @return true if newly enabled
	 */
	boolean enable(final Runnable initialTask, final Runnable continuation) {
		Objects.requireNonNull(initialTask, "initialTask must not be null");
		Objects.requireNonNull(continuation, "continuation must not be null");
		Runnable execution = locked(() -> {
			if (!unsafeEnable()) {
				return null;
			}
			nextTask = null == runningThread ? initialTask : continuation;
			Runnable current = unsafeStartNextTask();
			return () -> runTasks(current);
		});
		if (null == execution) {
			return false;
		}
		execution.run();
		return true;
	}

	/**
	 * Disables admission and discards pending work, optionally interrupting the running task.
	 *
	 * @return true if newly disabled
	 */
	public boolean disable() {
		Runnable afterDisable = locked(() -> {
			if (State.ENABLED != state) {
				return null;
			}
			state = State.DISABLED;
			nextTask = null;
			ScheduledFuture<?> previous = unsafeDetachScheduledTask();
			unsafeInterruptRunningTask();
			return () -> cancel(previous);
		});
		if (null == afterDisable) {
			return false;
		}
		afterDisable.run();
		return true;
	}

	/**
	 * Schedules execution with zero delay, replacing any waiting task.
	 * <p>
	 * Accepted waiting tasks may subsequently be replaced or discarded.
	 *
	 * @param task the task to execute
	 * @throws RejectedExecutionException if disabled or closed
	 * @see Executor#execute(Runnable)
	 */
	@Override
	public void execute(final Runnable task) {
		if (!tryExecute(task)) {
			throw new RejectedExecutionException("Task executor is disabled or closed");
		}
	}

	/**
	 * Schedules execution with zero delay, replacing any waiting task.
	 *
	 * @param task the task to execute
	 * @return true if accepted, false if disabled or closed
	 */
	public boolean tryExecute(final Runnable task) {
		return schedule(task, Duration.ZERO);
	}

	/**
	 * Replaces the next task with a task eligible after the supplied delay.
	 *
	 * @param task the task to execute
	 * @param delay delay measured from submission
	 * @return true if accepted, false if disabled or closed
	 */
	public boolean schedule(final Runnable task, final Duration delay) {
		Objects.requireNonNull(task, "task must not be null");
		Objects.requireNonNull(delay, "delay must not be null");
		Runnable afterSchedule = locked(() -> unsafeSchedule(task, delay));
		if (null == afterSchedule) {
			return false;
		}
		afterSchedule.run();
		return true;
	}

	/**
	 * Publishes the next task and returns the cancellation and execution work to perform outside the lock.
	 *
	 * @param task the task to execute
	 * @param delay delay measured from submission
	 * @return deferred work, or null if disabled
	 */
	@SuppressWarnings("resource")
	private Runnable unsafeSchedule(final Runnable task, final Duration delay) {
		if (State.ENABLED != state) {
			return null;
		}
		Submission previous = submission;
		Submission current = new Submission();
		submission = current;
		ScheduledFuture<?> future;
		try {
			future = scheduler.unwrap().schedule(() -> execute(current), delay.toMillis(), TimeUnit.MILLISECONDS);
		} catch (Throwable t) { // NOSONAR restore the previous submission if scheduling fails
			if (submission == current) {
				submission = previous;
			}
			throw t;
		}
		if (submission != current) {
			return () -> cancel(future);
		}
		ScheduledFuture<?> futureToCancel = scheduledTask == future ? null : scheduledTask;
		current.published = true;
		scheduledTask = current.triggered ? null : future;
		nextTask = task;
		Runnable next = unsafeStartNextTask();
		return () -> {
			try {
				cancel(futureToCancel);
			} finally {
				runTasks(next);
			}
		};
	}

	/**
	 * Makes the scheduled task eligible and starts it if idle. An inline callback is recorded until publication finishes.
	 *
	 * @param current scheduled submission identity
	 */
	private void execute(final Submission current) {
		Runnable task = locked(() -> {
			if (submission != current) {
				return null;
			}
			if (!current.published) {
				current.triggered = true;
				return null;
			}
			if (null == scheduledTask) {
				return null;
			}
			scheduledTask = null;
			return unsafeStartNextTask();
		});
		runTasks(task);
	}

	/**
	 * Claims the next eligible task. Called while holding the lock. The task is not run under the lock, allowing other
	 * threads to schedule new tasks while it executes.
	 *
	 * @return the task to run, or null
	 */
	private Runnable unsafeStartNextTask() {
		if (null != runningThread || null != scheduledTask || null == nextTask) {
			return null;
		}
		Runnable task = nextTask;
		nextTask = null;
		runningThread = Thread.currentThread();
		return task;
	}

	/**
	 * Runs tasks outside the lock, handing over ownership on completion.
	 *
	 * @param task the first task to run, or null
	 */
	private void runTasks(final Runnable task) {
		Runnable current = task;
		while (null != current) {
			boolean completed = false;
			try {
				current.run();
				completed = true;
			} finally {
				current = finishExecution(completed);
			}
		}
	}

	/**
	 * Releases ownership and claims the next eligible task atomically.
	 *
	 * @param completed whether the task completed normally
	 * @return the next task to run, or null
	 */
	private Runnable finishExecution(final boolean completed) {
		if (completed) {
			return locked(() -> {
				runningThread = null;
				return unsafeStartNextTask();
			});
		}
		ScheduledFuture<?> previous = locked(() -> {
			runningThread = null;
			nextTask = null;
			return unsafeDetachScheduledTask();
		});
		cancel(previous);
		return null;
	}

	/**
	 * Detaches the waiting future. This method is not thread safe and should be always be called while holding the lock.
	 * <p>
	 * This method does not cancel the future, allowing cancellation to be retried outside the lock.
	 *
	 * @return the previous scheduled future, or null
	 */
	private ScheduledFuture<?> unsafeDetachScheduledTask() {
		ScheduledFuture<?> previous = scheduledTask;
		submission = null;
		scheduledTask = null;
		return previous;
	}

	/**
	 * Cancels a detached future outside the lock, without interrupting running tasks.
	 *
	 * @param task the detached future
	 * @return true if the task is absent, done or successfully canceled
	 */
	private boolean cancel(final ScheduledFuture<?> task) {
		return Futures.isDone(task) || Futures.cancel(task, false, taskCancelRetry);
	}

	/**
	 * Requests interruption without releasing execution ownership. Called while holding the lock.
	 */
	private void unsafeInterruptRunningTask() {
		if (interruptOnCancel && null != runningThread) {
			runningThread.interrupt();
		}
	}

	/**
	 * Returns whether a task is waiting for its scheduled execution.
	 *
	 * @return true if a scheduled task is waiting
	 */
	public boolean isScheduled() {
		return locked(() -> Futures.isNotDone(scheduledTask));
	}

	/**
	 * Returns whether no task is waiting for its scheduled execution.
	 *
	 * @return true if no task is scheduled
	 */
	public boolean isNotScheduled() {
		return !isScheduled();
	}

	/**
	 * Returns whether a sequential task is waiting for execution.
	 *
	 * @return true if a task is pending
	 */
	public boolean isPending() {
		return locked(() -> null != nextTask && null == scheduledTask);
	}

	/**
	 * Returns whether execution is enabled.
	 *
	 * @return true if enabled
	 */
	public boolean isEnabled() {
		return locked(() -> State.ENABLED == state);
	}

	/**
	 * Returns whether execution is not enabled.
	 *
	 * @return true if disabled or closed
	 */
	public boolean isDisabled() {
		return !isEnabled();
	}

	/**
	 * Returns whether at least one task owns execution.
	 *
	 * @return true if running
	 */
	public boolean isRunning() {
		return locked(() -> null != runningThread);
	}

	/**
	 * Returns whether the executor is permanently closed.
	 *
	 * @return true if closed
	 */
	public boolean isClosed() {
		return locked(() -> State.CLOSED == state);
	}

	/**
	 * @see Lockable#lock()
	 */
	@Override
	public Lock lock() {
		return this.lock;
	}

	/**
	 * Permanently disables admission, discards pending work and shuts down the scheduler if managed.
	 * <p>
	 * The shutdown does not wait for termination, allowing a running task to close its own executor. If cancellation fails,
	 * forced shutdown may interrupt scheduler threads regardless of the interrupt-on-cancel configuration.
	 */
	@Override
	public void close() {
		Runnable afterClose = locked(() -> {
			if (State.CLOSED == state) {
				return null;
			}
			state = State.CLOSED;
			nextTask = null;
			ScheduledFuture<?> previous = unsafeDetachScheduledTask();
			unsafeInterruptRunningTask();
			return () -> {
				boolean canceled = false;
				try {
					canceled = cancel(previous);
				} finally {
					closeScheduler(canceled);
				}
			};
		});
		if (null != afterClose) {
			afterClose.run();
		}
	}

	/**
	 * Shuts down the scheduler if managed, without waiting for its termination. If cancellation failed, forces shutdown to
	 * prevent delayed callbacks from keeping the scheduler alive.
	 *
	 * @param canceled whether the scheduled task was successfully canceled or already done
	 */
	private void closeScheduler(final boolean canceled) {
		try {
			scheduler.closeIfManaged(() -> shutdownScheduler(canceled));
		} catch (RuntimeException e) {
			throw e;
		} catch (Exception e) {
			throw new IllegalStateException("Cannot close scheduler", e);
		}
	}

	/**
	 * Shuts down the scheduler, forcing shutdown if cancellation failed.
	 *
	 * @param canceled whether the scheduled task was successfully canceled
	 */
	@SuppressWarnings("resource")
	private void shutdownScheduler(final boolean canceled) throws InterruptedException {
		ScheduledExecutorService executor = scheduler.unwrap();
		if (canceled) {
			executor.shutdown();
		} else {
			List<Runnable> remaining = executor.shutdownNow();
			logger.warn("Scheduler forced shutdown with {} remaining tasks.", remaining.size());
			long timeoutMillis = terminationTimeout.toMillis();
			if (timeoutMillis > 0 && !isRunningOnCurrentThread()) {
				executor.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS);
			}
		}
	}

	/**
	 * Returns whether the current thread owns task execution.
	 *
	 * @return true if the current thread is running a task
	 */
	private boolean isRunningOnCurrentThread() {
		return locked(() -> Threads.isCurrent(runningThread));
	}

	/**
	 * Identity and publication state of a single scheduling operation. Guarded by the scheduler lock.
	 */
	private static class Submission {

		/**
		 * Whether the scheduler call has returned and the future has been published.
		 */
		private boolean published;

		/**
		 * Whether the callback ran before the future was published.
		 */
		private boolean triggered;
	}

	/**
	 * Builder for {@link SequentialTaskScheduler}.
	 *
	 * @author Radu Sebastian LAZIN
	 */
	public static class Builder {

		/**
		 * Required scoped scheduler.
		 */
		private ScopedResource<ScheduledExecutorService> scheduler;

		/**
		 * Retry strategy for scheduled task cancellation. Optional, defaults to no retry.
		 */
		private Retry taskCancelRetry;

		/**
		 * Optional wait after forced scheduler shutdown. Optional, defaults to zero (do not wait).
		 */
		private Duration terminationTimeout = Duration.ZERO;

		/**
		 * Optional logger, defaults to a no-op logger.
		 */
		private LoggerAdapter logger;

		/**
		 * Whether to interrupt the running task on disable or close. Optional, defaults to false.
		 */
		private boolean interruptOnCancel = Default.INTERRUPT_ON_CANCEL;

		/**
		 * Hide constructor to enforce usage of builder pattern.
		 */
		private Builder() {
			// empty
		}

		/**
		 * Builds the {@link SequentialTaskScheduler} instance with the provided configuration.
		 *
		 * @return a new instance of {@link SequentialTaskScheduler}
		 */
		public SequentialTaskScheduler build() {
			return new SequentialTaskScheduler(this);
		}

		/**
		 * Sets the scoped scheduler for executing delayed tasks.
		 *
		 * @param scheduler the scheduler, must not be null
		 * @return this builder for chaining
		 */
		public Builder scheduler(final ScopedResource<ScheduledExecutorService> scheduler) {
			this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
			return this;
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
		 * Configures the optional wait after forced scheduler shutdown.
		 *
		 * @param timeout nonnegative timeout
		 * @return this builder
		 */
		public Builder terminationTimeout(final Duration timeout) {
			Objects.requireNonNull(timeout, "timeout must not be null");
			if (timeout.isNegative()) {
				throw new IllegalArgumentException("terminationTimeout must be greater than or equal to zero");
			}
			this.terminationTimeout = timeout;
			return this;
		}

		/**
		 * Sets the logger for scheduler lifecycle events.
		 *
		 * @param logger the logger, optional, defaults to a no-op logger
		 * @return this builder for chaining
		 */
		public Builder logger(final LoggerAdapter logger) {
			this.logger = logger;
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
	}
}
