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

import java.util.Objects;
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
 * which executes on the running task's thread after completion. Disabling or closing discards pending work.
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
	 * Result of an atomic execution admission.
	 */
	private enum Admission {
		REJECTED,
		PENDING,
		RUNNING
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
	 * The latest pending sequential task, guarded by {@link #lock}.
	 */
	private Runnable pendingTask;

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
		this.executionPolicy = Objects.requireNonNull(executionPolicy, "executionPolicy must not be null");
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
			pendingTask = null;
			return true;
		});
	}

	/**
	 * Executes a task on the calling thread, or retains it as the latest pending task if sequential execution is busy.
	 * Pending tasks execute on the thread that owns the running execution.
	 *
	 * @param task the task to execute
	 * @return true if accepted (running or pending), false if disabled or closed
	 */
	public boolean execute(final Runnable task) {
		Objects.requireNonNull(task, "task must not be null");
		Admission admission = startExecution(task);
		if (Admission.REJECTED == admission) {
			return false;
		}
		if (Admission.RUNNING == admission) {
			runTasks(task);
		}
		return true;
	}

	/**
	 * Atomically admits an execution or replaces the pending sequential task.
	 *
	 * @param task the submitted task
	 * @return admission result
	 */
	private Admission startExecution(final Runnable task) {
		return atomic(() -> {
			if (State.ENABLED != state) {
				return Admission.REJECTED;
			}
			if (ExecutionPolicy.SEQUENTIAL == executionPolicy && 0 != running) {
				pendingTask = task;
				return Admission.PENDING;
			}
			++running;
			return Admission.RUNNING;
		});
	}

	/**
	 * Executes admitted tasks outside the lock, retaining ownership across sequential handovers.
	 * The first failure is propagated to the executing caller after pending work has been drained.
	 *
	 * @param task the first admitted task
	 */
	private void runTasks(final Runnable task) {
		Runnable current = task;
		Throwable failure = null;
		while (null != current) {
			try {
				current.run();
			} catch (Throwable e) {
				if (null == failure) {
					failure = e;
				} else if (failure != e) {
					failure.addSuppressed(e);
				}
			} finally {
				current = finishExecution();
			}
		}
		if (failure instanceof RuntimeException exception) {
			throw exception;
		}
		if (failure instanceof Error error) {
			throw error;
		}
		if (null != failure) {
			throw new IllegalStateException("Unexpected checked exception from task", failure);
		}
	}

	/**
	 * Atomically transfers execution ownership to a pending task or releases it.
	 *
	 * @return the next admitted task, or null if execution is finished
	 */
	private Runnable finishExecution() {
		return atomic(() -> {
			Runnable next = pendingTask;
			pendingTask = null;
			if (null == next) {
				--running;
			}
			return next;
		});
	}

	/**
	 * Returns whether a sequential task is waiting for execution.
	 *
	 * @return true if a task is pending
	 */
	public boolean isPending() {
		return atomic(() -> null != pendingTask);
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
			pendingTask = null;
		});
	}
}
