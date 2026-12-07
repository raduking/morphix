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
	 * A waiting task and its scheduler future. Identity invalidates obsolete callbacks.
	 * A null future means that the task is eligible for execution.
	 */
	private static class Submission {

		private final Runnable task;
		private volatile ScheduledFuture<?> future;

		Submission(final Runnable task) {
			this.task = task;
		}
	}

	/**
	 * Guards compound lifecycle and execution transitions.
	 */
	private final ReentrantLock lock = new ReentrantLock();

	private volatile State state = State.DISABLED;
	private volatile Thread runningThread;
	private volatile Submission pending;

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
	 * Enables execution and schedules the initial task with no delay.
	 * A running task retains ownership until it finishes.
	 *
	 * @param task the initial task
	 * @return true if newly enabled
	 */
	public boolean enableAndSchedule(final Runnable task) {
		return submitScheduled(task, Duration.ZERO, true);
	}

	/**
	 * Disables admission and discards pending work, optionally interrupting the running task.
	 *
	 * @return true if newly disabled
	 */
	public boolean disable() {
		Submission previous;
		lock.lock();
		try {
			if (State.ENABLED != state) {
				return false;
			}
			state = State.DISABLED;
			previous = detachPending();
			interruptRunningTask();
		} finally {
			lock.unlock();
		}
		cancel(previous);
		return true;
	}

	/**
	 * Executes immediately if idle, otherwise replaces the next task.
	 *
	 * @param task the task to execute
	 * @throws RejectedExecutionException if disabled or closed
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
		Submission previous;
		Runnable current;
		lock.lock();
		try {
			if (State.ENABLED != state) {
				return false;
			}
			previous = pending;
			pending = new Submission(task);
			current = claimPending();
		} finally {
			lock.unlock();
		}
		try {
			cancel(previous);
		} finally {
			runTasks(current);
		}
		return true;
	}

	/**
	 * Replaces the next task with a task eligible after the supplied delay.
	 *
	 * @param task the task to execute
	 * @param delay delay measured from submission
	 * @return true if accepted, false if disabled or closed
	 */
	public boolean schedule(final Runnable task, final Duration delay) {
		return submitScheduled(task, delay, false);
	}

	/**
	 * Publishes a scheduled submission atomically with its lifecycle transition.
	 * Cancellation is performed after releasing the lock.
	 */
	@SuppressWarnings("resource")
	private boolean submitScheduled(final Runnable task, final Duration delay, final boolean enable) {
		Objects.requireNonNull(task, "task must not be null");
		Objects.requireNonNull(delay, "delay must not be null");
		Submission previous;
		Submission submission = new Submission(task);
		boolean orphan;
		lock.lock();
		try {
			if (enable ? State.ENABLED == state : State.ENABLED != state) {
				return false;
			}
			if (enable && State.CLOSED == state) {
				throw new IllegalStateException("Cannot enable a closed managed task executor");
			}
			if (null == scheduler) {
				throw new IllegalStateException("No scheduler configured");
			}
			previous = pending;
			if (enable) {
				state = State.ENABLED;
			}
			pending = submission;
			try {
				submission.future = scheduler.unwrap()
						.schedule(() -> execute(submission), delay.toNanos(), TimeUnit.NANOSECONDS);
			} catch (RuntimeException | Error e) {
				if (pending == submission) {
					pending = previous;
					if (enable) {
						state = State.DISABLED;
					}
				}
				throw e;
			}
			orphan = pending != submission;
		} finally {
			lock.unlock();
		}
		try {
			if (null != previous && previous.future != submission.future) {
				cancel(previous);
			}
		} finally {
			if (orphan) {
				cancel(submission);
			}
		}
		return true;
	}

	/**
	 * Makes a scheduled submission eligible and claims it if idle.
	 */
	private void execute(final Submission submission) {
		Runnable task = locked(() -> {
			if (pending != submission) {
				return null;
			}
			submission.future = null;
			return claimPending();
		});
		runTasks(task);
	}

	/**
	 * Claims eligible work while holding the lock.
	 */
	private Runnable claimPending() {
		if (State.ENABLED != state || null != runningThread || null == pending || null != pending.future) {
			return null;
		}
		Runnable task = detachPending().task;
		runningThread = Thread.currentThread();
		return task;
	}

	/**
	 * Runs tasks outside the lock and transfers ownership on completion.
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

	private Runnable finishExecution(final boolean completed) {
		Submission discarded;
		lock.lock();
		try {
			runningThread = null;
			if (completed) {
				return claimPending();
			}
			discarded = detachPending();
		} finally {
			lock.unlock();
		}
		cancel(discarded);
		return null;
	}

	private Submission detachPending() {
		Submission previous = pending;
		pending = null;
		return previous;
	}

	private boolean cancel(final Submission submission) {
		ScheduledFuture<?> future = null == submission ? null : submission.future;
		return Futures.isDone(future) || Futures.cancel(future, false, taskCancelRetry);
	}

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
		Submission submission = pending;
		return null != submission && Futures.isNotDone(submission.future);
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
		Submission submission = pending;
		return null != submission && null == submission.future;
	}

	/**
	 * Returns whether execution is enabled.
	 *
	 * @return true if enabled
	 */
	public boolean isEnabled() {
		return State.ENABLED == state;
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
		return null != runningThread;
	}

	/**
	 * Returns whether the executor is permanently closed.
	 *
	 * @return true if closed
	 */
	public boolean isClosed() {
		return State.CLOSED == state;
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
		Submission previous;
		lock.lock();
		try {
			if (State.CLOSED == state) {
				return;
			}
			state = State.CLOSED;
			previous = detachPending();
			interruptRunningTask();
		} finally {
			lock.unlock();
		}
		boolean canceled = false;
		try {
			canceled = cancel(previous);
		} finally {
			closeScheduler(canceled);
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
			List<Runnable> remaining = executor.shutdownNow();
			remainingTasks.accept(remaining.size());
			if (!terminationTimeout.isZero() && runningThread != Thread.currentThread()) {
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
