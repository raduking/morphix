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

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.morphix.lang.function.Runnables;
import org.morphix.lang.resource.ScopedResource;
import org.morphix.lang.retry.Retry;
import org.morphix.lang.retry.WaitCounter;

/**
 * Test class for {@link ManagedTaskExecutor}.
 *
 * @author Radu Sebastian LAZIN
 */
class ManagedTaskExecutorTest {

	private static final String TEST_EXCEPTION_MESSAGE = "Expected test exception";

	@Test
	void shouldBeDisabledByDefault() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			assertThat(executor.isDisabled(), is(true));
			assertThat(executor.isRunning(), is(false));
			assertThat(executor.isClosed(), is(false));
		}
	}

	@Test
	void shouldEnableAndDisableIdempotently() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			assertThat(executor.enable(), is(true));
			assertThat(executor.isEnabled(), is(true));
			assertThat(executor.enable(), is(false));
			assertThat(executor.disable(), is(true));
			assertThat(executor.isDisabled(), is(true));
			assertThat(executor.disable(), is(false));
		}
	}

	@Test
	void shouldExecuteSynchronouslyOnCallingThread() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			Thread caller = Thread.currentThread();
			executor.enable();

			assertThat(executor.tryExecute(() -> {
				assertThat(Thread.currentThread(), is(caller));
				assertThat(executor.isRunning(), is(true));
			}), is(true));
			assertThat(executor.isRunning(), is(false));
		}
	}

	@Test
	void shouldRejectExecutionWhenDisabledOrClosed() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			Runnable task = mock(Runnable.class);

			assertThat(executor.tryExecute(task), is(false));

			executor.close();

			assertThat(executor.tryExecute(task), is(false));
			verify(task, never()).run();
			assertThat(executor.isClosed(), is(true));
			assertThat(executor.disable(), is(false));
			assertThrows(IllegalStateException.class, executor::enable);
		}
	}

	@Test
	void shouldReleaseExecutionWhenTaskThrows() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			executor.enable();

			assertThrows(IllegalStateException.class, () -> executor.tryExecute(() -> {
				throw new IllegalStateException(TEST_EXCEPTION_MESSAGE);
			}));
			assertThat(executor.isRunning(), is(false));
			assertThat(executor.tryExecute(Runnables.doNothing()), is(true));
		}
	}

	@Test
	@Timeout(10)
	void shouldRetainSequentialOwnershipAcrossDisableAndEnable() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		Runnable next = mock(Runnable.class);
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build();
				var workers = Executors.newVirtualThreadPerTaskExecutor()) {
			executor.enable();
			try {
				Future<Boolean> first = workers.submit(() -> executor.tryExecute(() -> {
					started.countDown();
					await(finish);
				}));

				assertThat(started.await(5, TimeUnit.SECONDS), is(true));
				assertThat(executor.disable(), is(true));
				assertThat(executor.isRunning(), is(true));
				assertThat(executor.enable(), is(true));
				assertThat(executor.tryExecute(next), is(true));
				assertThat(executor.isPending(), is(true));
				verify(next, never()).run();

				finish.countDown();

				assertThat(first.get(5, TimeUnit.SECONDS), is(true));
				assertThat(executor.isRunning(), is(false));
				assertThat(executor.isPending(), is(false));
				verify(next).run();
			} finally {
				finish.countDown();
			}
		}
	}

	@Test
	@Timeout(10)
	void shouldReplacePendingTaskWithoutInterruptingRunningTask() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		Runnable replaced = mock(Runnable.class);
		Runnable latest = mock(Runnable.class);

		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build();
				var workers = Executors.newVirtualThreadPerTaskExecutor()) {
			executor.enable();
			try {
				Future<Boolean> first = workers.submit(() -> executor.tryExecute(() -> {
					started.countDown();
					await(finish);
				}));
				assertThat(started.await(5, TimeUnit.SECONDS), is(true));

				assertThat(executor.tryExecute(replaced), is(true));
				assertThat(executor.tryExecute(latest), is(true));
				assertThat(executor.isPending(), is(true));
				verify(replaced, never()).run();
				verify(latest, never()).run();

				finish.countDown();
				assertThat(first.get(5, TimeUnit.SECONDS), is(true));

				verify(replaced, never()).run();
				verify(latest).run();
				assertThat(executor.isPending(), is(false));
				assertThat(executor.isRunning(), is(false));
			} finally {
				finish.countDown();
			}
		}
	}

	@Test
	void shouldTransferOwnershipToPendingTaskOnCallingThread() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			Thread caller = Thread.currentThread();
			Runnable pending = mock(Runnable.class);
			executor.enable();

			assertThat(executor.tryExecute(() -> {
				assertThat(executor.tryExecute(() -> {
					assertThat(Thread.currentThread(), is(caller));
					assertThat(executor.isRunning(), is(true));
					assertThat(executor.isPending(), is(false));
					pending.run();
				}), is(true));
				verify(pending, never()).run();
			}), is(true));

			verify(pending).run();
			assertThat(executor.isRunning(), is(false));
		}
	}

	@Test
	void shouldDiscardPendingTaskOnDisableEvenIfReenabled() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			Runnable pending = mock(Runnable.class);
			executor.enable();

			executor.tryExecute(() -> {
				assertThat(executor.tryExecute(pending), is(true));
				assertThat(executor.disable(), is(true));
				assertThat(executor.isPending(), is(false));
				assertThat(executor.isRunning(), is(true));
				assertThat(executor.enable(), is(true));
			});

			verify(pending, never()).run();
			assertThat(executor.isRunning(), is(false));
		}
	}

	@Test
	void shouldDiscardPendingTaskOnClose() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			Runnable pending = mock(Runnable.class);
			executor.enable();

			executor.tryExecute(() -> {
				assertThat(executor.tryExecute(pending), is(true));
				executor.close();
				assertThat(executor.isPending(), is(false));
				assertThat(executor.isRunning(), is(true));
			});

			verify(pending, never()).run();
			assertThat(executor.isClosed(), is(true));
			assertThat(executor.isRunning(), is(false));
		}
	}

	@Test
	void shouldDiscardPendingTaskAfterRunningTaskThrows() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			Runnable pending = mock(Runnable.class);
			IllegalStateException failure = new IllegalStateException(TEST_EXCEPTION_MESSAGE);
			executor.enable();

			assertThat(assertThrows(IllegalStateException.class, () -> executor.tryExecute(() -> {
				assertThat(executor.tryExecute(pending), is(true));
				throw failure;
			})), is(failure));

			verify(pending, never()).run();
			assertThat(executor.isRunning(), is(false));
			assertThat(executor.isPending(), is(false));
			assertThat(executor.tryExecute(Runnables.doNothing()), is(true));
		}
	}

	@Test
	void shouldRetainRunningOwnershipWhenClosedFromTask() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			executor.enable();

			assertThat(executor.tryExecute(() -> {
				executor.close();
				assertThat(executor.isClosed(), is(true));
				assertThat(executor.isRunning(), is(true));
			}), is(true));
			assertThat(executor.isRunning(), is(false));
			assertThat(executor.isClosed(), is(true));
		}
	}

	@Test
	@Timeout(10)
	@SuppressWarnings("resource")
	void shouldEnableAndScheduleWithoutWaitingForInitialTask() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		try (var scheduler = new ScheduledThreadPoolExecutor(1);
				ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
						.scheduler(ScopedResource.unmanaged(scheduler))
						.build()) {
			try {
				assertThat(executor.enableAndSchedule(() -> {
					started.countDown();
					await(finish);
				}), is(true));
				assertThat(started.await(5, TimeUnit.SECONDS), is(true));
				assertThat(executor.isEnabled(), is(true));
				assertThat(executor.isRunning(), is(true));
				assertThat(executor.enableAndSchedule(Runnables.doNothing()), is(false));
			} finally {
				finish.countDown();
			}
		}
	}

	@Test
	void shouldRemainDisabledWhenInitialSchedulingFails() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			assertThrows(IllegalStateException.class, () -> executor.enableAndSchedule(Runnables.doNothing()));
			assertThat(executor.isDisabled(), is(true));
		}
	}

	@Test
	@Timeout(10)
	@SuppressWarnings("resource")
	void shouldScheduleTaskForDelayedExecution() throws Exception {
		try (var scheduler = new ScheduledThreadPoolExecutor(1);
				ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
						.scheduler(ScopedResource.unmanaged(scheduler))
						.build()) {
			CountDownLatch ran = new CountDownLatch(1);
			executor.enable();

			assertThat(executor.schedule(ran::countDown, Duration.ofMillis(20)), is(true));
			assertThat(ran.await(5, TimeUnit.SECONDS), is(true));
			assertThat(executor.isNotScheduled(), is(true));
		}
	}

	@Test
	@Timeout(10)
	@SuppressWarnings("resource")
	void shouldReplaceScheduledTaskInSequentialMode() throws Exception {
		try (var scheduler = new ScheduledThreadPoolExecutor(1);
				ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
						.scheduler(ScopedResource.unmanaged(scheduler))
						.build()) {
			Runnable replaced = mock(Runnable.class);
			CountDownLatch ran = new CountDownLatch(1);
			executor.enable();

			assertThat(executor.schedule(replaced, Duration.ofDays(1)), is(true));
			assertThat(executor.isScheduled(), is(true));
			assertThat(executor.schedule(ran::countDown, Duration.ZERO), is(true));
			assertThat(ran.await(5, TimeUnit.SECONDS), is(true));
			verify(replaced, never()).run();
			assertThat(executor.isNotScheduled(), is(true));
		}
	}

	@Test
	@SuppressWarnings("resource")
	void shouldIgnoreObsoleteScheduledCallback() {
		ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
		ScheduledFuture<?> firstFuture = mock(ScheduledFuture.class);
		ScheduledFuture<?> secondFuture = mock(ScheduledFuture.class);
		ArgumentCaptor<Runnable> callbacks = ArgumentCaptor.forClass(Runnable.class);
		when(scheduler.schedule(callbacks.capture(), anyLong(), any(TimeUnit.class)))
				.thenAnswer(invocation -> callbacks.getAllValues().size() == 1 ? firstFuture : secondFuture);

		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
				.scheduler(ScopedResource.unmanaged(scheduler))
				.build()) {
			Runnable first = mock(Runnable.class);
			Runnable second = mock(Runnable.class);
			executor.enable();

			assertThat(executor.schedule(first, Duration.ZERO), is(true));
			assertThat(executor.schedule(second, Duration.ofDays(1)), is(true));
			verify(firstFuture).cancel(false);

			callbacks.getAllValues().get(0).run();

			verify(first, never()).run();
			verify(second, never()).run();
			assertThat(executor.isScheduled(), is(true));

			callbacks.getAllValues().get(1).run();

			verify(second).run();
			assertThat(executor.isNotScheduled(), is(true));
			assertThat(executor.isRunning(), is(false));
		}
	}

	@Test
	@Timeout(10)
	@SuppressWarnings("resource")
	void shouldRetainDelayedTaskUntilRunningTaskFinishes() throws Exception {
		try (var scheduler = new ScheduledThreadPoolExecutor(1);
				ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
						.scheduler(ScopedResource.unmanaged(scheduler))
						.build()) {
			Runnable next = mock(Runnable.class);
			executor.enable();

			executor.tryExecute(() -> {
				assertThat(executor.schedule(next, Duration.ZERO), is(true));
				try {
					scheduler.submit(Runnables.doNothing()).get(5, TimeUnit.SECONDS);
				} catch (Exception e) {
					throw new AssertionError(e);
				}
				assertThat(executor.isPending(), is(true));
				verify(next, never()).run();
			});

			verify(next).run();
			assertThat(executor.isRunning(), is(false));
		}
	}

	@Test
	@Timeout(10)
	@SuppressWarnings("resource")
	void shouldCancelScheduledTaskWhenDisabled() {
		try (var scheduler = new ScheduledThreadPoolExecutor(1);
				ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
						.scheduler(ScopedResource.unmanaged(scheduler))
						.build()) {
			scheduler.setRemoveOnCancelPolicy(true);
			Runnable task = mock(Runnable.class);
			executor.enable();

			assertThat(executor.schedule(task, Duration.ofDays(1)), is(true));
			assertThat(executor.disable(), is(true));
			assertThat(executor.isNotScheduled(), is(true));
			assertThat(scheduler.getQueue().isEmpty(), is(true));
			assertThat(executor.enable(), is(true));
			verify(task, never()).run();
		}
	}

	@Test
	@Timeout(10)
	@SuppressWarnings("resource")
	void shouldReplaceDelayedTaskWithImmediateTask() {
		try (var scheduler = new ScheduledThreadPoolExecutor(1);
				ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
						.scheduler(ScopedResource.unmanaged(scheduler))
						.build()) {
			Runnable replaced = mock(Runnable.class);
			Runnable latest = mock(Runnable.class);
			executor.enable();

			assertThat(executor.schedule(replaced, Duration.ofDays(1)), is(true));
			assertThat(executor.tryExecute(latest), is(true));

			verify(replaced, never()).run();
			verify(latest).run();
			assertThat(executor.isNotScheduled(), is(true));
		}
	}

	@Test
	@Timeout(10)
	@SuppressWarnings("resource")
	void shouldReplaceImmediatePendingTaskWithDelayedTask() {
		try (var scheduler = new ScheduledThreadPoolExecutor(1);
				ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
						.scheduler(ScopedResource.unmanaged(scheduler))
						.build()) {
			Runnable replaced = mock(Runnable.class);
			Runnable latest = mock(Runnable.class);
			executor.enable();

			executor.tryExecute(() -> {
				assertThat(executor.tryExecute(replaced), is(true));
				assertThat(executor.schedule(latest, Duration.ofDays(1)), is(true));
			});

			verify(replaced, never()).run();
			verify(latest, never()).run();
			assertThat(executor.isRunning(), is(false));
			assertThat(executor.isScheduled(), is(true));
		}
	}

	@Test
	@SuppressWarnings("resource")
	void shouldCancelScheduledTasksOnCloseWithoutClosingScheduler() {
		try (var scheduler = new ScheduledThreadPoolExecutor(1);
				ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
						.scheduler(ScopedResource.unmanaged(scheduler))
						.build()) {
			scheduler.setRemoveOnCancelPolicy(true);
			executor.enable();
			assertThat(executor.schedule(Runnables.doNothing(), Duration.ofDays(1)), is(true));

			executor.close();

			assertThat(executor.isNotScheduled(), is(true));
			assertThat(scheduler.getQueue().isEmpty(), is(true));
			assertThat(scheduler.isShutdown(), is(false));
			assertThat(executor.schedule(Runnables.doNothing(), Duration.ZERO), is(false));
		}
	}

	@Test
	@Timeout(10)
	void shouldInterruptRunningTaskOnDisableWhenConfigured() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);

		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
				.interruptOnCancel(true)
				.build();
				var workers = Executors.newVirtualThreadPerTaskExecutor()) {
			executor.enable();
			try {
				Future<Boolean> execution = workers.submit(() -> executor.tryExecute(() -> {
					started.countDown();
					try {
						finish.await();
					} catch (InterruptedException e) {
						interrupted.countDown();
						await(finish);
						Thread.currentThread().interrupt();
					}
				}));

				assertThat(started.await(5, TimeUnit.SECONDS), is(true));
				assertThat(executor.disable(), is(true));
				assertThat(interrupted.await(5, TimeUnit.SECONDS), is(true));
				assertThat(executor.isRunning(), is(true));

				finish.countDown();
				assertThat(execution.get(5, TimeUnit.SECONDS), is(true));
				assertThat(executor.isRunning(), is(false));
			} finally {
				finish.countDown();
			}
		}
	}

	@Test
	@Timeout(10)
	@SuppressWarnings("resource")
	void shouldInterruptScheduledExecutionOnCloseWhenConfigured() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);

		try (var scheduler = new ScheduledThreadPoolExecutor(1);
				ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
						.scheduler(ScopedResource.unmanaged(scheduler))
						.interruptOnCancel(true)
						.build()) {
			executor.enable();
			try {
				assertThat(executor.schedule(() -> {
					started.countDown();
					try {
						finish.await();
					} catch (InterruptedException e) {
						interrupted.countDown();
						Thread.currentThread().interrupt();
					}
				}, Duration.ZERO), is(true));

				assertThat(started.await(5, TimeUnit.SECONDS), is(true));
				executor.close();
				assertThat(interrupted.await(5, TimeUnit.SECONDS), is(true));
				scheduler.submit(Runnables.doNothing()).get(5, TimeUnit.SECONDS);

				assertThat(executor.isClosed(), is(true));
				assertThat(executor.isRunning(), is(false));
			} finally {
				finish.countDown();
			}
		}
	}

	@Test
	@Timeout(10)
	@SuppressWarnings("resource")
	void shouldCloseManagedScheduler() throws Exception {
		try (var scheduler = new ScheduledThreadPoolExecutor(1);
				ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
						.scheduler(ScopedResource.managed(scheduler))
						.build()) {
			executor.enable();
			Runnable task = mock(Runnable.class);
			assertThat(executor.schedule(task, Duration.ofDays(1)), is(true));

			executor.close();

			assertThat(scheduler.isShutdown(), is(true));
			assertThat(scheduler.awaitTermination(5, TimeUnit.SECONDS), is(true));
			assertThat(executor.isNotScheduled(), is(true));
			verify(task, never()).run();
		}
	}

	@Test
	@Timeout(10)
	@SuppressWarnings("resource")
	void shouldAllowScheduledTaskToCloseItsManagedExecutor() throws Exception {
		CountDownLatch closed = new CountDownLatch(1);
		try (var scheduler = new ScheduledThreadPoolExecutor(1);
				ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
						.scheduler(ScopedResource.managed(scheduler))
						.build()) {
			executor.enable();
			assertThat(executor.schedule(() -> {
				executor.close();
				closed.countDown();
			}, Duration.ZERO), is(true));

			assertThat(closed.await(5, TimeUnit.SECONDS), is(true));
			assertThat(scheduler.awaitTermination(5, TimeUnit.SECONDS), is(true));
			assertThat(executor.isClosed(), is(true));
			assertThat(executor.isRunning(), is(false));
		}
	}

	@Test
	@SuppressWarnings("resource")
	void shouldRetryCancellationBeforeShuttingDownManagedScheduler() {
		ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
		ScheduledFuture<?> future = mock(ScheduledFuture.class);
		when(scheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> future);
		when(future.cancel(false)).thenReturn(false, true);

		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
				.scheduler(ScopedResource.managed(scheduler))
				.taskCancelRetry(Retry.of(WaitCounter.of(3, Duration.ZERO)))
				.build()) {
			executor.enable();
			assertThat(executor.schedule(Runnables.doNothing(), Duration.ofDays(1)), is(true));

			executor.close();

			verify(future, times(2)).cancel(false);
			verify(scheduler).shutdown();
			verify(scheduler, never()).shutdownNow();
			assertThat(executor.isNotScheduled(), is(true));
		}
	}

	@Test
	@SuppressWarnings("resource")
	void shouldForceShutdownManagedSchedulerWhenCancellationFails() {
		ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
		ScheduledFuture<?> future = mock(ScheduledFuture.class);
		when(scheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> future);

		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
				.scheduler(ScopedResource.managed(scheduler))
				.taskCancelRetry(Retry.of(WaitCounter.of(3, Duration.ZERO)))
				.build()) {
			executor.enable();
			assertThat(executor.schedule(Runnables.doNothing(), Duration.ofDays(1)), is(true));

			executor.close();

			verify(future, times(3)).cancel(false);
			verify(scheduler).shutdownNow();
			verify(scheduler, never()).shutdown();
			assertThat(executor.isClosed(), is(true));
			assertThat(executor.isNotScheduled(), is(true));
		}
	}

	@Test
	@SuppressWarnings("resource")
	void shouldNotShutdownUnmanagedSchedulerWhenCancellationFails() {
		ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
		ScheduledFuture<?> future = mock(ScheduledFuture.class);
		ArgumentCaptor<Runnable> callback = ArgumentCaptor.forClass(Runnable.class);
		when(scheduler.schedule(callback.capture(), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> future);

		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
				.scheduler(ScopedResource.unmanaged(scheduler))
				.build()) {
			Runnable task = mock(Runnable.class);
			executor.enable();
			assertThat(executor.schedule(task, Duration.ofDays(1)), is(true));

			executor.close();
			callback.getValue().run();

			verify(future).cancel(false);
			verify(scheduler, never()).shutdown();
			verify(scheduler, never()).shutdownNow();
			verify(task, never()).run();
		}
	}

	@Test
	@SuppressWarnings("resource")
	void shouldStopRetryingWhenFutureCompletes() {
		ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
		ScheduledFuture<?> future = mock(ScheduledFuture.class);
		when(scheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> future);
		when(future.isDone()).thenReturn(false, false, true);

		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder()
				.scheduler(ScopedResource.managed(scheduler))
				.taskCancelRetry(Retry.of(WaitCounter.of(3, Duration.ZERO)))
				.build()) {
			executor.enable();
			assertThat(executor.schedule(Runnables.doNothing(), Duration.ofDays(1)), is(true));

			executor.close();

			verify(future).cancel(false);
			verify(scheduler).shutdown();
			verify(scheduler, never()).shutdownNow();
		}
	}

	@Test
	void shouldExecuteUsingExecutorInterface() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			Executor standardExecutor = executor;
			Runnable task = mock(Runnable.class);
			executor.enable();

			standardExecutor.execute(task);

			verify(task).run();
			assertThat(executor.isRunning(), is(false));
		}
	}

	@Test
	void shouldThrowRejectedExecutionExceptionUsingExecutorInterface() {
		try (ManagedTaskExecutor executor = ManagedTaskExecutor.builder().build()) {
			Executor standardExecutor = executor;
			Runnable task = mock(Runnable.class);

			assertThrows(RejectedExecutionException.class, () -> standardExecutor.execute(task));

			executor.close();

			assertThrows(RejectedExecutionException.class, () -> standardExecutor.execute(task));
			verify(task, never()).run();
		}
	}

	private static void await(final CountDownLatch latch) {
		try {
			assertThat(latch.await(5, TimeUnit.SECONDS), is(true));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError("Thread interrupted", e);
		}
	}
}
