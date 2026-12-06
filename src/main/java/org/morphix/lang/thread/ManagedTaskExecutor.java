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
import java.util.concurrent.atomic.AtomicReference;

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
	 * Lifecycle and number of admitted executions, updated together.
	 *
	 * @param state the lifecycle
	 * @param running the number of admitted executions
	 */
	private record Status(State state, int running) {

		/**
		 * Returns a new status with the given next state and the same number of admitted executions.
		 *
		 * @param nextState the next state
		 * @return a new status object
		 */
		Status withState(final State nextState) {
			return new Status(nextState, running);
		}

		/**
		 * Returns a new status with the same state and executions plus 1.
		 *
		 * @return a new status with the same state and executions plus 1
		 */
		Status start() {
			return new Status(state, running + 1);
		}

		/**
		 * Returns a new status with the same state and executions minus 1.
		 *
		 * @return a new status with the same state and executions minus 1
		 */
		Status finish() {
			return new Status(state, running - 1);
		}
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
	 * The current status.
	 */
	private final AtomicReference<Status> status = new AtomicReference<>(new Status(State.DISABLED, 0));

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
		Status previous = status.getAndUpdate(current -> State.DISABLED == current.state()
				? current.withState(State.ENABLED)
				: current);
		if (State.CLOSED == previous.state()) {
			throw new IllegalStateException("Cannot enable a closed managed task executor");
		}
		return State.DISABLED == previous.state();
	}

	/**
	 * Disables admission of new tasks without interrupting admitted tasks.
	 *
	 * @return true if newly disabled
	 */
	public boolean disable() {
		Status previous = status.getAndUpdate(current -> State.ENABLED == current.state()
				? current.withState(State.DISABLED)
				: current);
		return State.ENABLED == previous.state();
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
			status.updateAndGet(Status::finish);
		}
	}

	/**
	 * Atomically admits an execution without changing lifecycle.
	 *
	 * @return true if admitted
	 */
	private boolean startExecution() {
		while (true) {
			Status current = status.get();
			if (State.ENABLED != current.state()) {
				return false;
			}
			if (ExecutionPolicy.SEQUENTIAL == executionPolicy && 0 != current.running()) {
				return false;
			}
			if (status.compareAndSet(current, current.start())) {
				return true;
			}
		}
	}

	/**
	 * Returns whether execution is enabled.
	 *
	 * @return true if enabled
	 */
	public boolean isEnabled() {
		return State.ENABLED == status.get().state();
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
		return 0 != status.get().running();
	}

	/**
	 * Returns whether the executor is permanently closed.
	 *
	 * @return true if closed
	 */
	public boolean isClosed() {
		return State.CLOSED == status.get().state();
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
		status.updateAndGet(current -> current.withState(State.CLOSED));
	}
}
