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

import org.morphix.reflection.Constructors;

/**
 * Manages the lifecycle and execution policy of tasks.
 * <p>
 * An executor starts disabled. Closing is permanent. Disabling or closing does not release ownership of a running task:
 * ownership is released only when the task returns or throws.
 * <p>
 * This initial implementation supports synchronous execution. A sequential executor rejects immediate execution
 * requests while busy until pending task support is introduced.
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
		lock.lock();
		try {
			if (State.CLOSED == state) {
				throw new IllegalStateException("Cannot enable a closed managed task executor");
			}
			if (State.ENABLED == state) {
				return false;
			}
			state = State.ENABLED;
			return true;
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Disables admission of new tasks without interrupting admitted tasks.
	 *
	 * @return true if newly disabled
	 */
	public boolean disable() {
		lock.lock();
		try {
			if (State.ENABLED != state) {
				return false;
			}
			state = State.DISABLED;
			return true;
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Executes a task synchronously if enabled and allowed by the execution policy.
	 *
	 * @param task the task to execute
	 * @return true if executed, false if not admitted
	 */
	public boolean execute(final Runnable task) {
		Objects.requireNonNull(task, "task must not be null");
		if (!startExecution()) {
			return false;
		}
		try {
			task.run();
			return true;
		} finally {
			finishExecution();
		}
	}

	/**
	 * Atomically admits an execution without changing lifecycle.
	 *
	 * @return true if admitted
	 */
	private boolean startExecution() {
		lock.lock();
		try {
			if (State.ENABLED != state) {
				return false;
			}
			if (ExecutionPolicy.SEQUENTIAL == executionPolicy && 0 != running) {
				return false;
			}
			++running;
			return true;
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Releases execution ownership after a task returns or throws.
	 */
	private void finishExecution() {
		lock.lock();
		try {
			--running;
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Returns whether execution is enabled.
	 *
	 * @return true if enabled
	 */
	public boolean isEnabled() {
		lock.lock();
		try {
			return State.ENABLED == state;
		} finally {
			lock.unlock();
		}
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
		lock.lock();
		try {
			return 0 != running;
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Returns whether the executor is permanently closed.
	 *
	 * @return true if closed
	 */
	public boolean isClosed() {
		lock.lock();
		try {
			return State.CLOSED == state;
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Returns the configured execution policy.
	 *
	 * @return the execution policy
	 */
	public ExecutionPolicy getExecutionPolicy() {
		return executionPolicy;
	}

	/**
	 * Permanently disables admission. Admitted tasks retain ownership until they finish.
	 */
	@Override
	public void close() {
		lock.lock();
		try {
			state = State.CLOSED;
		} finally {
			lock.unlock();
		}
	}
}
