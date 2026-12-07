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
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Provides operations that execute while holding a lock supplied by the implementing component.
 *
 * @author Radu Sebastian LAZIN
 */
@FunctionalInterface
public interface Lockable {

	/**
	 * Returns the lock used by this component. Implementations must return the same lock for all protected operations.
	 *
	 * @return the lock
	 */
	Lock lock();

	/**
	 * Executes an action while holding the lock.
	 *
	 * @param <T> action result type
	 * @param action action to execute
	 * @return the action result
	 */
	default <T> T locked(final Supplier<T> action) {
		return Synchronized.with(lock(), action);
	}

	/**
	 * Executes an action while holding the lock.
	 *
	 * @param action action to execute
	 */
	default void locked(final Runnable action) {
		Synchronized.with(lock(), action);
	}

	/**
	 * Creates a lockable component using the supplied lock.
	 *
	 * @param lock the lock, must not be null
	 * @return the lockable component
	 */
	static Lockable of(final Lock lock) {
		Objects.requireNonNull(lock, "lock must not be null");
		return () -> lock;
	}

	/**
	 * Creates a lockable component with a new reentrant lock.
	 *
	 * @return the lockable component
	 */
	static Lockable of() {
		return of(new ReentrantLock());
	}
}
