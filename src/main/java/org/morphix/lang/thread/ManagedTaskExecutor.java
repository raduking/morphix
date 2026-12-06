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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Manages the lifecycle and sequential execution of tasks.
 * <p>
 * An executor starts disabled. Closing is permanent. Disabling or closing does not release ownership of a running task:
 * ownership is released only when the task returns or throws.
 * <p>
 * An idle executor executes on the calling thread. The executor retains only the latest waiting task,
 * which executes when its delay has elapsed and the running task has completed. Disabling, closing or a task failure
 * discards pending work.
 *
 * @author Radu Sebastian LAZIN
 */
public class ManagedTaskExecutor implements AutoCloseable {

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
	 * The externally managed scheduler, or null for synchronous execution only.
	 */
	private final ScheduledExecutorService scheduler;

	/**
	 * The future of the next task, while its delay has not been processed, guarded by {@link #lock}.
	 */
	private ScheduledFuture<?> scheduledTask;

	/**
	 * Identifies the current scheduled submission, guarded by {@link #lock}.
	 */
	private long scheduledGeneration;

	/**
	 * Guards lifecycle and execution ownership. Never held while running a task.
	 */
	private final ReentrantLock lock = new ReentrantLock();

	/**
	 * The current lifecycle state, guarded by {@link #lock}.
	 */
	private State state = State.DISABLED;

	/**
	 * Whether a task owns execution, guarded by {@link #lock}.
	 */
	private boolean running;

	/**
	 * The next sequential task to execute, guarded by {@link #lock}.
	 */
	private Runnable nextTask;

	/**
	 * Creates a disabled executor for synchronous execution.
	 */
	public ManagedTaskExecutor() {
		this(null);
	}

	/**
	 * Creates a disabled executor with an externally managed scheduler.
	 *
	 * @param scheduler externally managed scheduler, or null for synchronous execution only
	 */
	public ManagedTaskExecutor(final ScheduledExecutorService scheduler) {
		this.scheduler = scheduler;
	}

	/**
	 * Enables execution without starting a task.
	 *
	 * @return true if newly enabled
	 * @throws IllegalStateException if closed
	 */
	public boolean enable() {
		return atomic(() -> {
			if (State.CLOSED == state) {
				throw new IllegalStateException("Cannot enable a closed managed task executor");
			}
			if (State.ENABLED == state) {
				return false;
			}
			state = State.ENABLED;
			return true;
		});
	}

	/**
	 * Disables admission and discards pending work without interrupting admitted tasks.
	 *
	 * @return true if newly disabled
	 */
	public boolean disable() {
		return atomic(() -> {
			if (State.ENABLED != state) {
				return false;
			}
			state = State.DISABLED;
			nextTask = null;
			cancelScheduledTask();
			return true;
		});
	}

	/**
	 * Executes immediately if idle, otherwise replaces the next task.
	 *
	 * @param task the task to execute
	 * @return true if accepted, false if disabled or closed
	 */
	public boolean execute(final Runnable task) {
		Objects.requireNonNull(task, "task must not be null");
		Runnable current;
		lock.lock();
		try {
			if (State.ENABLED != state) {
				return false;
			}
			cancelScheduledTask();
			nextTask = task;
			current = startNextTask();
		} finally {
			lock.unlock();
		}
		runTasks(current);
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
		return atomic(() -> {
			if (State.ENABLED != state) {
				return false;
			}
			if (null == scheduler) {
				throw new IllegalStateException("No scheduler configured");
			}
			long generation = scheduledGeneration + 1;
			ScheduledFuture<?> future = scheduler.schedule(() -> executeScheduled(generation), delay.toNanos(), TimeUnit.NANOSECONDS);
			cancelScheduledTask();
			scheduledGeneration = generation;
			scheduledTask = future;
			nextTask = task;
			return true;
		});
	}

	/**
	 * Makes the scheduled task eligible and starts it if idle.
	 *
	 * @param generation scheduled submission identity
	 */
	private void executeScheduled(final long generation) {
		Runnable task = atomic(() -> {
			if (generation != scheduledGeneration || null == scheduledTask) {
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
		if (running || null != scheduledTask || null == nextTask) {
			return null;
		}
		Runnable task = nextTask;
		nextTask = null;
		running = true;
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
		return atomic(() -> {
			running = false;
			if (!completed) {
				nextTask = null;
				cancelScheduledTask();
			}
			return startNextTask();
		});
	}

	/**
	 * Cancels the waiting future without interrupting running tasks. Called while holding the lock.
	 */
	private void cancelScheduledTask() {
		if (null != scheduledTask) {
			ScheduledFuture<?> future = scheduledTask;
			scheduledTask = null;
			future.cancel(false);
		}
	}

	/**
	 * Returns whether a task is waiting for its scheduled execution.
	 *
	 * @return true if a scheduled task is waiting
	 */
	public boolean isScheduled() {
		return atomic(() -> null != scheduledTask && !scheduledTask.isDone());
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
		return atomic(() -> null != nextTask && null == scheduledTask);
	}

	/**
	 * Returns whether execution is enabled.
	 *
	 * @return true if enabled
	 */
	public boolean isEnabled() {
		return atomic(() -> State.ENABLED == state);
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
		return atomic(() -> running);
	}

	/**
	 * Returns whether the executor is permanently closed.
	 *
	 * @return true if closed
	 */
	public boolean isClosed() {
		return atomic(() -> State.CLOSED == state);
	}

	private <T> T atomic(final Supplier<T> supplier) {
		return Synchronized.with(lock, supplier);
	}

	private void atomic(final Runnable runnable) {
		Synchronized.with(lock, runnable);
	}

	/**
	 * Permanently disables admission and discards pending work. Admitted tasks retain ownership until they finish.
	 */
	@Override
	public void close() {
		atomic(() -> {
			state = State.CLOSED;
			nextTask = null;
			cancelScheduledTask();
		});
	}
}
