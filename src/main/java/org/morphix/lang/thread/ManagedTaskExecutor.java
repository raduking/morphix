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
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.morphix.reflection.Constructors;

/**
 * Manages the lifecycle and execution policy of tasks.
 * <p>
 * An executor starts disabled. Closing is permanent. Disabling or closing does not release ownership of a running task:
 * ownership is released only when the task returns or throws.
 * <p>
 * An idle executor executes on the calling thread. A busy sequential executor retains only the latest pending task,
 * which executes on the running task's thread after successful completion. Disabling, closing or a task failure
 * discards pending work.
 *
 * @author Radu Sebastian LAZIN
 */
public class ManagedTaskExecutor implements AutoCloseable {

	/**
	 * Execution policies.
	 */
	public enum ExecutionPolicy {

		/**
		 * At most one task may execute at a time.
		 */
		SEQUENTIAL,

		/**
		 * Multiple tasks may execute concurrently.
		 */
		CONCURRENT
	}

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
	 * Default configuration.
	 */
	public static class Default {

		/**
		 * Default execution policy.
		 */
		public static final ExecutionPolicy EXECUTION_POLICY = ExecutionPolicy.SEQUENTIAL;

		/**
		 * Hide constructor.
		 */
		private Default() {
			throw Constructors.unsupportedOperationException();
		}
	}

	/**
	 * The execution policy.
	 */
	private final ExecutionPolicy executionPolicy;

	/**
	 * The externally managed scheduler, or null for synchronous execution only.
	 */
	private final ScheduledExecutorService scheduler;

	/**
	 * Scheduled tasks waiting for admission, guarded by {@link #lock}.
	 */
	private final Map<Object, ScheduledFuture<?>> scheduledTasks = new HashMap<>();

	/**
	 * Guards lifecycle and execution ownership. Never held while running a task.
	 */
	private final ReentrantLock lock = new ReentrantLock();

	/**
	 * The current lifecycle state, guarded by {@link #lock}.
	 */
	private State state = State.DISABLED;

	/**
	 * The number of admitted executions, guarded by {@link #lock}.
	 */
	private int running;

	/**
	 * The next sequential task to execute, guarded by {@link #lock}.
	 */
	private Runnable nextTask;

	/**
	 * Creates a disabled executor with the default execution policy.
	 */
	public ManagedTaskExecutor() {
		this(Default.EXECUTION_POLICY);
	}

	/**
	 * Creates a disabled executor with the supplied execution policy.
	 *
	 * @param executionPolicy the execution policy
	 */
	public ManagedTaskExecutor(final ExecutionPolicy executionPolicy) {
		this(executionPolicy, null);
	}

	/**
	 * Creates a disabled executor with the supplied scheduler and default execution policy.
	 *
	 * @param scheduler externally managed scheduler
	 */
	public ManagedTaskExecutor(final ScheduledExecutorService scheduler) {
		this(Default.EXECUTION_POLICY, scheduler);
	}

	/**
	 * Creates a disabled executor with the supplied execution policy and scheduler.
	 * The scheduler is not shut down by this executor.
	 *
	 * @param executionPolicy the execution policy
	 * @param scheduler externally managed scheduler, or null for synchronous execution only
	 */
	public ManagedTaskExecutor(final ExecutionPolicy executionPolicy, final ScheduledExecutorService scheduler) {
		this.executionPolicy = Objects.requireNonNull(executionPolicy, "executionPolicy must not be null");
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
			cancelScheduledTasks();
			return true;
		});
	}

	/**
	 * Executes a task on the calling thread, or retains it as the latest pending task if sequential execution is busy.
	 * Pending tasks execute on the thread that owns the running execution. If a task throws, pending work is discarded and
	 * the exception propagates normally.
	 *
	 * @param task the task to execute
	 * @return true if accepted (running or pending), false if disabled or closed
	 */
	public boolean execute(final Runnable task) {
		Objects.requireNonNull(task, "task must not be null");
		return execute(task, null);
	}

	/**
	 * Schedules execution after the supplied delay. In sequential mode, replaces the previous waiting task.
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
			Object token = new Object();
			ScheduledFuture<?> future = scheduler.schedule(() -> {
				execute(task, token);
			}, delay.toNanos(), TimeUnit.NANOSECONDS);
			if (ExecutionPolicy.SEQUENTIAL == executionPolicy) {
				cancelScheduledTasks();
				nextTask = null;
			}
			scheduledTasks.put(token, future);
			return true;
		});
	}

	/**
	 * Admits immediate and scheduled executions through the same path.
	 *
	 * @param task the task to execute
	 * @param token scheduled submission identity, or null for immediate execution
	 * @return true if accepted
	 */
	private boolean execute(final Runnable task, final Object token) {
		lock.lock();
		try {
			if (State.ENABLED != state) {
				return false;
			}
			if (null != token && null == scheduledTasks.remove(token)) {
				return false;
			}
			if (ExecutionPolicy.SEQUENTIAL == executionPolicy) {
				cancelScheduledTasks();
			}
			if (ExecutionPolicy.SEQUENTIAL == executionPolicy && 0 != running) {
				nextTask = task;
				return true;
			}
			++running;
		} finally {
			lock.unlock();
		}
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
		return true;
	}

	/**
	 * Transfers ownership to the pending task after successful completion, or releases ownership. Pending work is discarded
	 * if the running task fails.
	 *
	 * @param completed whether the task completed normally
	 * @return the next task, or null if execution is finished
	 */
	private Runnable finishExecution(final boolean completed) {
		return atomic(() -> {
			Runnable next = completed ? nextTask : null;
			nextTask = null;
			if (!completed && ExecutionPolicy.SEQUENTIAL == executionPolicy) {
				cancelScheduledTasks();
			}
			if (null == next) {
				--running;
			}
			return next;
		});
	}

	/**
	 * Cancels scheduled tasks without interrupting running tasks. Called while holding the lock.
	 */
	private void cancelScheduledTasks() {
		for (ScheduledFuture<?> future : scheduledTasks.values()) {
			future.cancel(false);
		}
		scheduledTasks.clear();
	}

	/**
	 * Returns whether a task is waiting for its scheduled execution.
	 *
	 * @return true if a scheduled task is waiting
	 */
	public boolean isScheduled() {
		return atomic(() -> scheduledTasks.values().stream().anyMatch(future -> !future.isDone()));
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
		return atomic(() -> null != nextTask);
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
		return atomic(() -> 0 != running);
	}

	/**
	 * Returns whether the executor is permanently closed.
	 *
	 * @return true if closed
	 */
	public boolean isClosed() {
		return atomic(() -> State.CLOSED == state);
	}

	/**
	 * Returns the configured execution policy.
	 *
	 * @return the execution policy
	 */
	public ExecutionPolicy getExecutionPolicy() {
		return executionPolicy;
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
			cancelScheduledTasks();
		});
	}
}
