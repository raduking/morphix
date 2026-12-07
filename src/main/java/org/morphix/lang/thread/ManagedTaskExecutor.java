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
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntConsumer;

import org.morphix.async.Futures;
import org.morphix.lang.Nullables;
import org.morphix.lang.resource.ScopedResource;
import org.morphix.lang.retry.Retry;
import org.morphix.reflection.Constructors;

/**
 * Manages the lifecycle and sequential execution of tasks.
 * <p>
 * An executor starts disabled. Closing is permanent. Disabling or closing does not release ownership of a running task:
 * ownership is released only when the task returns or throws.
 * <p>
 * An idle executor executes on the calling thread. The executor retains only the latest waiting task, which executes
 * when its delay has elapsed and the running task has completed. Disabling, closing or a task failure discards pending
 * work. Interruption on disable or close is optional and cooperative. The executor does not clear a thread's
 * interrupted status.
 *
 * @author Radu Sebastian LAZIN
 */
public class ManagedTaskExecutor implements Executor, Lockable, AutoCloseable {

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
	 * The scoped scheduler, or null for synchronous execution only.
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

	private final Duration terminationTimeout;
	private final IntConsumer remainingTasks;

	/**
	 * The future of the next task, while its delay has not been processed, guarded by {@link #lock}.
	 */
	private ScheduledFuture<?> scheduledTask;

	/**
	 * Identifies the current scheduled submission, guarded by {@link #lock}.
	 */
	private long scheduleVersion;

	/**
	 * Guards lifecycle and execution ownership. Never held while running a task.
	 */
	private final ReentrantLock lock = new ReentrantLock();

	/**
	 * The current lifecycle state, guarded by {@link #lock}.
	 */
	private State state = State.DISABLED;

	/**
	 * The thread owning execution, guarded by {@link #lock}.
	 */
	private Thread runningThread;

	/**
	 * The next sequential task to execute, guarded by {@link #lock}.
	 */
	private Runnable nextTask;

	/**
	 * Constructor with builder.
	 *
	 * @param builder the builder
	 */
	private ManagedTaskExecutor(final Builder builder) {
		this.scheduler = builder.scheduler;
		this.interruptOnCancel = builder.interruptOnCancel;
		this.taskCancelRetry = Nullables.nonNullOrDefault(builder.taskCancelRetry, Retry::noRetry);
		this.terminationTimeout = builder.terminationTimeout;
		this.remainingTasks = builder.remainingTasks;
	}

	/**
	 * Creates a new builder for {@link ManagedTaskExecutor}.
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
		return locked(this::enableLocked);
	}

	/**
	 * Enables execution while holding the lock.
	 *
	 * @return true if newly enabled
	 */
	private boolean enableLocked() {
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
	 * Enables execution and schedules the initial task with zero delay.
	 * The task runs on the scheduler, not on the enabling thread.
	 *
	 * @param task the initial task
	 * @return true if newly enabled
	 * @throws IllegalStateException if closed or no scheduler was supplied
	 */
	boolean enableAndSchedule(final Runnable task) {
		Objects.requireNonNull(task, "task must not be null");
		Runnable afterSchedule = locked(() -> {
			if (!enableLocked()) {
				return null;
			}
			long version = scheduleVersion;
			try {
				return scheduleLocked(task, Duration.ZERO);
			} catch (RuntimeException | Error e) {
				if (State.ENABLED == state && version == scheduleVersion) {
					state = State.DISABLED;
				}
				throw e;
			}
		});
		if (null == afterSchedule) {
			return false;
		}
		afterSchedule.run();
		return true;
	}

	/**
	 * Enables execution and atomically claims the initial task when idle. If execution is still owned by an earlier
	 * activation, retains a continuation instead. The running task may replace that continuation with its normal next
	 * submission.
	 *
	 * @param initialTask the task to execute when idle
	 * @param continuation the task to execute when the previous owner releases execution
	 * @return true if newly enabled
	 */
	boolean enable(final Runnable initialTask, final Runnable continuation) {
		Objects.requireNonNull(initialTask, "initialTask must not be null");
		Objects.requireNonNull(continuation, "continuation must not be null");
		Runnable execution = locked(() -> {
			if (!enableLocked()) {
				return null;
			}
			nextTask = null == runningThread ? initialTask : continuation;
			Runnable current = startNextTask();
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
			ScheduledFuture<?> previous = detachScheduledTask();
			interruptRunningTask();
			return () -> cancel(previous);
		});
		if (null == afterDisable) {
			return false;
		}
		afterDisable.run();
		return true;
	}

	/**
	 * Executes immediately if idle, otherwise replaces the next task.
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
	 * Executes immediately if idle, otherwise replaces the next task.
	 *
	 * @param task the task to execute
	 * @return true if accepted, false if disabled or closed
	 */
	public boolean tryExecute(final Runnable task) {
		Objects.requireNonNull(task, "task must not be null");
		Runnable execution = locked(() -> {
			if (State.ENABLED != state) {
				return null;
			}
			ScheduledFuture<?> previous = detachScheduledTask();
			nextTask = task;
			Runnable current = startNextTask();
			return () -> {
				try {
					cancel(previous);
				} finally {
					runTasks(current);
				}
			};
		});
		if (null == execution) {
			return false;
		}
		execution.run();
		return true;
	}

	/**
	 * Replaces the next task with a task eligible after the supplied delay.
	 *
	 * @param task the task to execute
	 * @param delay delay measured from submission
	 * @return true if accepted, false if disabled or closed
	 * @throws IllegalStateException if no scheduler was supplied
	 */
	public boolean schedule(final Runnable task, final Duration delay) {
		Objects.requireNonNull(task, "task must not be null");
		Objects.requireNonNull(delay, "delay must not be null");
		Runnable afterSchedule = locked(() -> scheduleLocked(task, delay));
		if (null == afterSchedule) {
			return false;
		}
		afterSchedule.run();
		return true;
	}

	/**
	 * Schedules a task while holding the lock and returns its deferred cancellation action.
	 *
	 * @param task the task to execute
	 * @param delay delay measured from submission
	 * @return cancellation action, or null if execution is disabled
	 */
	@SuppressWarnings("resource")
	private Runnable scheduleLocked(final Runnable task, final Duration delay) {
		if (State.ENABLED != state) {
			return null;
		}
		if (null == scheduler) {
			throw new IllegalStateException("No scheduler configured");
		}
		long version = scheduleVersion + 1;
		ScheduledFuture<?> future = scheduler.unwrap()
				.schedule(() -> execute(version), delay.toNanos(), TimeUnit.NANOSECONDS);
		if (State.ENABLED != state || scheduleVersion + 1 != version) {
			return () -> cancel(future);
		}
		ScheduledFuture<?> previous = detachScheduledTask();
		scheduleVersion = version;
		scheduledTask = future;
		nextTask = task;
		return () -> {
			if (previous != future) {
				cancel(previous);
			}
		};
	}

	/**
	 * Makes the scheduled task eligible and starts it if idle.
	 *
	 * @param version scheduled submission identity
	 */
	private void execute(final long version) {
		Runnable task = locked(() -> {
			if (version != scheduleVersion || null == scheduledTask) {
				return null;
			}
			scheduledTask = null;
			return startNextTask();
		});
		runTasks(task);
	}

	/**
	 * Claims the next eligible task. Called while holding the lock.
	 *
	 * @return the task to run, or null
	 */
	private Runnable startNextTask() {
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
				return startNextTask();
			});
		}
		ScheduledFuture<?> previous = locked(() -> {
			runningThread = null;
			nextTask = null;
			return detachScheduledTask();
		});
		cancel(previous);
		return null;
	}

	/**
	 * Detaches the waiting future. Called while holding the lock.
	 *
	 * @return the previous scheduled future, or null
	 */
	private ScheduledFuture<?> detachScheduledTask() {
		ScheduledFuture<?> previous = scheduledTask;
		++scheduleVersion;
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
	private void interruptRunningTask() {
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
			ScheduledFuture<?> previous = detachScheduledTask();
			interruptRunningTask();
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
		if (null == scheduler) {
			return;
		}
		try {
			scheduler.closeIfManaged(() -> closeRefreshScheduler(canceled));
		} catch (RuntimeException e) {
			throw e;
		} catch (Exception e) {
			throw new IllegalStateException("Cannot close scheduler", e);
		}
	}

	/**
	 * Closes the refresh scheduler by attempting to cancel any currently scheduled task. If cancellation fails, it forces a
	 * shutdown of the scheduler and logs remaining tasks count.
	 *
	 * @param cancelled whether the scheduled task was successfully cancelled
	 */
	@SuppressWarnings("resource")
	private void closeRefreshScheduler(final boolean canceled) throws InterruptedException {
		ScheduledExecutorService executor = scheduler.unwrap();
		if (canceled) {
			executor.shutdown();
		} else {
			var remaining = executor.shutdownNow();
			int count = null == remaining ? 0 : remaining.size();
			remainingTasks.accept(count);
			if (!terminationTimeout.isZero() && !locked(() -> runningThread == Thread.currentThread())) {
				executor.awaitTermination(terminationTimeout.toMillis(), TimeUnit.MILLISECONDS);
			}
		}
	}

	/**
	 * Builder for {@link ManagedTaskExecutor}.
	 *
	 * @author Radu Sebastian LAZIN
	 */
	public static class Builder {

		/**
		 * Scoped scheduler. Optional, defaults to synchronous execution only.
		 */
		private ScopedResource<ScheduledExecutorService> scheduler;

		/**
		 * Retry strategy for scheduled task cancellation. Optional, defaults to no retry.
		 */
		private Retry taskCancelRetry;

		private Duration terminationTimeout = Duration.ZERO;
		private IntConsumer remainingTasks = count -> {
			// empty
		};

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
		 * Builds the {@link ManagedTaskExecutor} instance with the provided configuration.
		 *
		 * @return a new instance of {@link ManagedTaskExecutor}
		 */
		public ManagedTaskExecutor build() {
			return new ManagedTaskExecutor(this);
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

		Builder remainingTasks(final IntConsumer consumer) {
			this.remainingTasks = Objects.requireNonNull(consumer);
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
