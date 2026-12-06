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
package org.morphix.async;

import java.util.concurrent.Future;

import org.morphix.lang.retry.Retry;
import org.morphix.reflection.Constructors;

/**
 * {@link Future} utility methods.
 *
 * @author Radu Sebastian LAZIN
 */
public final class Futures {

	/**
	 * Private constructor to prevent instantiation.
	 */
	private Futures() {
		throw Constructors.unsupportedOperationException();
	}

	/**
	 * Returns true if the given task is {@code null} or already done, false otherwise.
	 *
	 * @param task the task to check
	 * @return true if the given task is {@code null} or already done, false otherwise
	 */
	public static boolean isDone(final Future<?> task) {
		return null == task || task.isDone();
	}

	/**
	 * Returns true if the given task is not {@code null} and not done, false otherwise.
	 *
	 * @param task the task to check
	 * @return true if the given task is not {@code null} and not done, false otherwise
	 */
	public static boolean isNotDone(final Future<?> task) {
		return !isDone(task);
	}

	/**
	 * Attempts to cancel the given task if it is not {@code null}.
	 *
	 * @param task the task to cancel
	 * @param interrupt whether to interrupt the thread executing the task
	 * @return true if cancellation succeeded, false otherwise
	 */
	public static boolean cancel(final Future<?> task, final boolean interrupt) {
		return null != task && task.cancel(interrupt);
	}

	/**
	 * Attempts cancellation until the task is done or the retry policy is exhausted.
	 *
	 * @param task the task to cancel
	 * @param interrupt whether to interrupt the thread executing the task
	 * @param retry cancellation retry policy
	 * @return true if the task is absent, done or successfully cancelled
	 */
	public static boolean cancel(final Future<?> task, final boolean interrupt, final Retry retry) {
		return retry.until(() -> isDone(task) || cancel(task, interrupt), Boolean::booleanValue);
	}
}
