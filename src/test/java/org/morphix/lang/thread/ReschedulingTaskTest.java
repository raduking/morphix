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
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.morphix.lang.Holder;
import org.morphix.lang.function.ExecutionWrapper;
import org.morphix.lang.function.LoggerAdapter;
import org.morphix.lang.function.Predicates;
import org.morphix.lang.function.Runnables;
import org.morphix.lang.logging.JulLoggerAdapter;
import org.morphix.lang.resource.ScopedResource;
import org.morphix.lang.retry.Retry;
import org.morphix.lang.retry.WaitCounter;
import org.morphix.reflection.Constructors;
import org.morphix.reflection.Methods;
import org.morphix.utils.Tests;

/**
 * Test class for {@link ReschedulingTask}.
 *
 * @author Radu Sebastian LAZIN
 */
class ReschedulingTaskTest {

	private static final LoggerAdapter LOGGER = JulLoggerAdapter.of(ReschedulingTaskTest.class);

	private static final String TASK_NAME = "test-task";
	private static final Duration DELAY = Duration.ofMillis(100);

	private ScheduledExecutorService executor;

	private ScopedResource<ScheduledExecutorService> scheduler() {
		executor = Executors.newSingleThreadScheduledExecutor();
		return ScopedResource.unmanaged(executor);
	}

	@BeforeAll
	static void setup() throws Exception {
		Tests.configureLogging("src/test/resources/test-logging.properties");
	}

	@AfterEach
	void tearDown() {
		if (null != executor) {
			executor.shutdownNow();
		}
	}

	private static String getTaskName() {
		String name = Methods.getCallerMethodName((clsName, methodName) -> methodName).orElse("unknown");
		return TASK_NAME + "-" + name.replaceAll("[^A-Z]", "").toLowerCase();
	}

	@Nested
	class DefaultValuesTests {

		@Test
		void shouldThrowExceptionWhenTryingToInstantiate() {
			UnsupportedOperationException e = Tests.verifyDefaultConstructorThrows(ReschedulingTask.Default.class);

			assertThat(e.getMessage(), equalTo(Constructors.MESSAGE_THIS_CLASS_SHOULD_NOT_BE_INSTANTIATED));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldUseDefaultValuesWhenNotProvided() {
			ScopedResource<ScheduledExecutorService> scheduler = scheduler();

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler)
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.build();

			assertThat(task.getTaskCancelRetry(), is(Retry.noRetry()));
			assertThat(task.getMinDelay(), is(ReschedulingTask.Default.MIN_DELAY));
			assertThat(task.getLogger(), is(LoggerAdapter.none()));
			assertThat(task.isInterruptOnCancel(), is(ReschedulingTask.Default.INTERRUPT_ON_CANCEL));
			assertThat(task.getExecutionWrapper(), is(ExecutionWrapper.EMPTY));
			assertThat(task.getTerminationTimeout(), is(ReschedulingTask.Default.TERMINATION_TIMEOUT));
		}
	}

	@Nested
	class BuilderValidationTests {

		@Test
		@SuppressWarnings("resource")
		void shouldBuildSuccessfullyWhenAllRequiredFieldsAreProvided() {
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.build();

			assertThat(task, is(notNullValue()));
			assertThat(task.getName(), is(TASK_NAME));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldUseDefaultNameWhenNotProvided() {
			ReschedulingTask task = ReschedulingTask.builder()
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.build();

			assertThat(task.getName(), equalTo("rescheduling-task-" + System.identityHashCode(task)));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldUseDefaultSchedulerWhenNotProvided() throws Exception {
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.task(Runnables.doNothing())
					.nextDelay(DELAY)
					.build();

			assertThat(task.getScheduler(), is(notNullValue()));
			assertThat(task.getScheduler().isManaged(), is(true));

			task.close();
		}

		@Test
		@SuppressWarnings("resource")
		void shouldThrowExceptionWhenTaskIsNull() {
			ReschedulingTask.Builder taskBuilder = ReschedulingTask.builder()
					.name("test-task")
					.scheduler(scheduler())
					.nextDelay(() -> Duration.ofMillis(100));

			NullPointerException ex = assertThrows(NullPointerException.class, taskBuilder::build);

			assertThat(ex.getMessage(), is("refreshTask must not be null"));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldThrowExceptionWhenNextDelayIsNull() {
			ReschedulingTask.Builder taskBuilder = ReschedulingTask.builder()
					.name("test-task")
					.scheduler(scheduler())
					.task(Runnables.doNothing());

			NullPointerException ex = assertThrows(NullPointerException.class, taskBuilder::build);

			assertThat(ex.getMessage(), is("nextDelaySupplier must not be null"));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldThrowExceptionWhenMinDelayIsNegative() {
			ReschedulingTask.Builder taskBuilder = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.minDelay(Duration.ofMillis(-1));

			IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, taskBuilder::build);

			assertThat(ex.getMessage(), is("minDelay must be positive"));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldThrowExceptionWhenMinDelayIsZero() {
			ReschedulingTask.Builder taskBuilder = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.minDelay(Duration.ZERO);

			IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, taskBuilder::build);

			assertThat(ex.getMessage(), is("minDelay must be positive"));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldThrowExceptionWhenTerminationTimeoutIsNegative() {
			ReschedulingTask.Builder taskBuilder = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.terminationTimeout(Duration.ofMillis(-1));

			IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, taskBuilder::build);

			assertThat(ex.getMessage(), is("terminationTimeout must be greater than or equal to zero"));
		}

		@Test
		void shouldThrowExceptionWhenNameSetterReceivesNull() {
			ReschedulingTask.Builder builder = ReschedulingTask.builder();

			NullPointerException ex = assertThrows(NullPointerException.class, () -> builder.name(null));

			assertThat(ex.getMessage(), is("name must not be null"));
		}

		@Test
		void shouldThrowExceptionWhenSchedulerSetterReceivesNull() {
			ReschedulingTask.Builder builder = ReschedulingTask.builder();

			NullPointerException ex = assertThrows(NullPointerException.class, () -> builder.scheduler(null));

			assertThat(ex.getMessage(), is("scheduler must not be null"));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotThrowExceptionWhenTerminationTimeoutIsZero() {
			ReschedulingTask.Builder taskBuilder = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.terminationTimeout(Duration.ZERO);

			assertDoesNotThrow(taskBuilder::build);
		}
	}

	@Nested
	class InitialStateTests {

		@Test
		@SuppressWarnings("resource")
		void shouldHaveDeterministicInitialState() {
			ScopedResource<ScheduledExecutorService> scheduler = scheduler();

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler)
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.build();

			assertThat(task.getTaskCancelRetry(), is(Retry.noRetry()));
			assertThat(task.getMinDelay(), is(ReschedulingTask.Default.MIN_DELAY));
			assertThat(task.getLogger(), is(LoggerAdapter.none()));
			assertThat(task.isInterruptOnCancel(), is(ReschedulingTask.Default.INTERRUPT_ON_CANCEL));

			assertThat(task.getName(), is(TASK_NAME));
			assertThat(task.getScheduler(), is(scheduler));
			assertThat(task.getRefreshTask(), sameInstance(Runnables.doNothing()));
			assertThat(task.getLogger(), is(LoggerAdapter.none()));
			assertThat(task.getNextDelay(), is(DELAY));

			assertThat(task.isEnabled(), is(false));
			assertThat(task.isDisabled(), is(true));
			assertThat(task.isScheduled(), is(false));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldBeDisabledByDefault() {
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.build();

			assertThat(task.isEnabled(), is(false));
			assertThat(task.isDisabled(), is(true));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotBeScheduledInitially() {
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.build();

			assertThat(task.isScheduled(), is(false));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldUseCustomLogger() {
			LoggerAdapter logger = (level, message, args) -> {
				// empty
			};

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.logger(logger)
					.build();

			assertThat(task.getLogger(), is(logger));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldUseCustomMinDelay() {
			Duration minDelay = Duration.ofSeconds(1);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.minDelay(minDelay)
					.build();

			assertThat(task.getMinDelay(), is(minDelay));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldUseCustomTaskCancelRetry() {
			Retry retry = Retry.defaultRetry();

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.taskCancelRetry(retry)
					.build();

			assertThat(task.getTaskCancelRetry(), is(retry));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldUseCustomInterruptOnCancel() {
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.interruptOnCancel(true)
					.build();

			assertThat(task.isInterruptOnCancel(), is(true));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldUseFixedDelay() {
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(DELAY)
					.build();

			assertThat(task.getNextDelay(), is(DELAY));
		}
	}

	@Nested
	class LifecycleTests {

		@Test
		@SuppressWarnings("resource")
		void shouldEnableTaskAndExecuteAtLeastOnce() throws InterruptedException {
			CountDownLatch latch = new CountDownLatch(1);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(latch::countDown)
					.nextDelay(() -> DELAY)
					.logger(LOGGER)
					.build();
			boolean enabled = task.enable();

			boolean executed = latch.await(1, TimeUnit.SECONDS);

			assertThat(enabled, is(true));
			assertThat(task.isEnabled(), is(true));
			assertThat(executed, is(true));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotEnableTaskTwice() {
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.logger(LOGGER)
					.build();

			assertThat(task.enable(), is(true));
			assertThat(task.enable(), is(false));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldDisableTaskSuccessfully() {
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.logger(LOGGER)
					.build();

			task.enable();
			boolean disabled = task.disable();

			assertThat(disabled, is(true));
			assertThat(task.isDisabled(), is(true));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotDisableTaskTwice() {
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.logger(LOGGER)
					.build();

			task.enable();
			assertThat(task.disable(), is(true));
			assertThat(task.disable(), is(false));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldRescheduleTaskMultipleTimes() throws InterruptedException {
			AtomicInteger counter = new AtomicInteger();
			CountDownLatch latch = new CountDownLatch(3);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(() -> {
						counter.incrementAndGet();
						latch.countDown();
					})
					.nextDelay(() -> Duration.ofMillis(50))
					.minDelay(Duration.ofMillis(10))
					.logger(LOGGER)
					.build();

			task.enable();

			boolean completed = latch.await(2, TimeUnit.SECONDS);
			task.disable();

			assertThat(completed, is(true));
			assertThat(counter.get(), greaterThanOrEqualTo(3));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldRespectMinimumDelay() throws InterruptedException {
			long minDelayMillis = 100;

			AtomicInteger counter = new AtomicInteger();
			CountDownLatch latch = new CountDownLatch(2);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(() -> {
						counter.incrementAndGet();
						latch.countDown();
					})
					.nextDelay(() -> Duration.ZERO)
					.minDelay(Duration.ofMillis(minDelayMillis))
					.logger(LOGGER)
					.build();

			long start = System.nanoTime();
			task.enable();

			boolean completed = latch.await(2, TimeUnit.SECONDS);
			long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

			task.disable();

			assertThat(completed, is(true));
			assertThat(elapsedMillis, greaterThanOrEqualTo(minDelayMillis));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldHandleExceptionsAndContinueScheduling() throws InterruptedException {
			AtomicInteger counter = new AtomicInteger();
			CountDownLatch latch = new CountDownLatch(2);
			RuntimeException simulatedException = new RuntimeException("Simulated failure");

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(() -> {
						counter.incrementAndGet();
						latch.countDown();
						throw simulatedException;
					})
					.nextDelay(() -> Duration.ofMillis(10))
					.logger(LOGGER)
					.build();
			task.enable();

			boolean completed = latch.await(1, TimeUnit.SECONDS);
			task.disable();

			assertThat(completed, is(true));
			assertThat(counter.get(), greaterThanOrEqualTo(2));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldReportScheduledState() throws InterruptedException {
			CountDownLatch latch = new CountDownLatch(1);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(() -> {
						Threads.safeSleep(Duration.ofMillis(50));
						latch.countDown();
						Threads.safeSleep(Duration.ofMillis(50));
					})
					.nextDelay(() -> Duration.ofHours(2))
					.logger(LOGGER)
					.build();

			assertThat(task.isScheduled(), is(false));
			assertThat(task.isNotScheduled(), is(true));

			task.enable();

			assertThat(task.isScheduled(), is(true));
			assertThat(task.isNotScheduled(), is(false));

			latch.await(1, TimeUnit.SECONDS);

			assertThat(task.isScheduled(), is(true));

			task.disable();

			assertThat(task.isScheduled(), is(false));
			assertThat(task.isNotScheduled(), is(true));
		}

		@Test
		@SuppressWarnings("resource")
		@Timeout(5)
		void shouldNotScheduleTaskWhenDisabled() {
			AtomicInteger counter = new AtomicInteger();
			CountDownLatch taskLatch = new CountDownLatch(1);
			CountDownLatch disableLatch = new CountDownLatch(1);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(() -> {
						counter.incrementAndGet();
						taskLatch.countDown();
						Threads.safeWait(disableLatch);
					})
					.nextDelay(() -> DELAY)
					.logger(LOGGER)
					.build();

			Thread.ofVirtual().start(() -> {
				Threads.safeWait(taskLatch);
				task.disable();
				disableLatch.countDown();
			});

			task.enable();

			Threads.safeWait(disableLatch, Duration.ofSeconds(2));

			assertThat(counter.get(), is(1));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldSkipExecutionWhenDisabled() {
			AtomicInteger counter = new AtomicInteger();

			Holder<ReschedulingTask> taskHolder = Holder.empty();

			LoggerAdapter logger = mock(LoggerAdapter.class);
			doAnswer(invocation -> {
				// we disable before the execute is called
				return taskHolder.get().disable();
			}).when(logger).debug(eq("[{}] Enabling rescheduling task."), any(Object[].class));

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(counter::incrementAndGet)
					.nextDelay(() -> DELAY)
					.logger(logger)
					.build();
			taskHolder.set(task);

			assertThat(task.isDisabled(), is(true));

			task.enable();

			assertThat(counter.get(), is(0));
			assertThat(task.isScheduled(), is(false));
		}
	}

	@Nested
	class CloseAndResourceManagementTests {

		@ParameterizedTest
		@CsvSource({
				"true, true",
				"true, false",
				"false, true",
				"false, false"
		})
		@SuppressWarnings("resource")
		void shouldRejectEnableAfterClose(final boolean managed, final boolean initiallyEnabled) throws Exception {
			Runnable refreshTask = mock(Runnable.class);
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(scheduledFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doReturn(true).when(scheduledFuture).cancel(anyBoolean());
			ScopedResource<ScheduledExecutorService> resource = managed
					? ScopedResource.managed(scheduledExecutor)
					: ScopedResource.unmanaged(scheduledExecutor);
			ReschedulingTask task = ReschedulingTask.builder()
					.scheduler(resource)
					.task(refreshTask)
					.nextDelay(DELAY)
					.build();
			if (initiallyEnabled) {
				task.enable();
			}

			task.close();

			assertThrows(IllegalStateException.class, task::enable);
			assertThat(task.disable(), is(false));
			task.close();
			assertThrows(IllegalStateException.class, task::enable);
			assertThat(task.isEnabled(), is(false));
			assertThat(task.isDisabled(), is(true));
			assertThat(task.isScheduled(), is(false));
			verify(refreshTask, times(initiallyEnabled ? 1 : 0)).run();
			verify(scheduledExecutor, times(initiallyEnabled ? 1 : 0))
					.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldRejectEnableWhileCloseIsCleaningUpEvenIfCleanupFails() {
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			Runnable refreshTask = mock(Runnable.class);
			ReschedulingTask task = ReschedulingTask.builder()
					.scheduler(ScopedResource.managed(scheduledExecutor))
					.task(refreshTask)
					.nextDelay(DELAY)
					.build();
			IllegalStateException failure = new IllegalStateException("Scheduler cleanup failed");
			doAnswer(invocation -> {
				assertThrows(IllegalStateException.class, task::enable);
				throw failure;
			}).when(scheduledExecutor).close();

			assertThat(assertThrows(IllegalStateException.class, task::close), is(sameInstance(failure)));

			assertThrows(IllegalStateException.class, task::enable);
			assertThat(task.isDisabled(), is(true));
			verify(refreshTask, never()).run();
			verify(scheduledExecutor, never()).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldDisableTaskWhenClosed() throws Exception {
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.build();

			task.enable();
			assertThat(task.isEnabled(), is(true));

			task.close();

			assertThat(task.isDisabled(), is(true));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldCancelScheduledTaskWhenClosed() throws Exception {
			CountDownLatch latch = new CountDownLatch(1);

			ScheduledExecutorService scheduledExecutor = Executors.newSingleThreadScheduledExecutor();
			ScopedResource<ScheduledExecutorService> scheduler = ScopedResource.managed(scheduledExecutor);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler)
					.task(latch::countDown)
					.nextDelay(() -> Duration.ofSeconds(5))
					.build();
			task.enable();
			Threads.safeWait(latch);

			assertThat(task.isScheduled(), is(true));

			task.close();

			assertThat(task.isScheduled(), is(false));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotShutdownUnmanagedSchedulerOnClose() throws Exception {
			ScheduledExecutorService scheduledExecutor = Executors.newSingleThreadScheduledExecutor();
			ScopedResource<ScheduledExecutorService> resource = ScopedResource.unmanaged(scheduledExecutor);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(resource)
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.build();

			task.enable();
			task.close();

			assertThat(scheduledExecutor.isShutdown(), is(false));

			scheduledExecutor.shutdownNow();
		}

		@Test
		@SuppressWarnings("resource")
		void shouldCloseManagedSchedulerFromItsOwnRefresh() throws Exception {
			AtomicReference<ReschedulingTask> taskReference = new AtomicReference<>();
			AtomicReference<Thread> refreshThread = new AtomicReference<>();
			AtomicInteger executions = new AtomicInteger();
			CountDownLatch closeStarted = new CountDownLatch(1);
			CountDownLatch closeReturned = new CountDownLatch(1);
			CountDownLatch cleanup = new CountDownLatch(1);

			ScheduledThreadPoolExecutor scheduledExecutor = new ScheduledThreadPoolExecutor(1) {

				@Override
				public boolean awaitTermination(final long timeout, final TimeUnit unit) throws InterruptedException {
					// allow the test to escape a worker waiting for its own termination on failure
					if (Thread.currentThread() == refreshThread.get()) {
						if (0 == cleanup.getCount()) {
							throw new IllegalStateException("Self-close deadlock cleanup");
						}
						return super.awaitTermination(Math.min(unit.toNanos(timeout), TimeUnit.MILLISECONDS.toNanos(100)),
								TimeUnit.NANOSECONDS);
					}
					return super.awaitTermination(timeout, unit);
				}
			};

			ReschedulingTask task = ReschedulingTask.builder()
					.scheduler(ScopedResource.managed(scheduledExecutor))
					.task(() -> {
						if (2 == executions.incrementAndGet()) {
							refreshThread.set(Thread.currentThread());
							closeStarted.countDown();
							assertDoesNotThrow(() -> taskReference.get().close());
							closeReturned.countDown();
						}
					})
					.nextDelay(DELAY)
					.minDelay(DELAY)
					.build();
			taskReference.set(task);

			try {
				assertThat(task.enable(), is(true));
				assertThat(closeStarted.await(5, TimeUnit.SECONDS), is(true));
				assertThat(closeReturned.await(2, TimeUnit.SECONDS), is(true));
				assertThat(scheduledExecutor.awaitTermination(5, TimeUnit.SECONDS), is(true));
				assertThat(task.isDisabled(), is(true));
				assertThat(task.isNotScheduled(), is(true));
				assertThat(executions.get(), is(2));
			} finally {
				cleanup.countDown();
				scheduledExecutor.shutdownNow();
				assertThat(scheduledExecutor.awaitTermination(5, TimeUnit.SECONDS), is(true));
				task.close();
			}
		}

		@Test
		@SuppressWarnings("resource")
		void shouldShutdownManagedSchedulerOnClose() throws Exception {
			ScheduledExecutorService scheduledExecutor = Executors.newSingleThreadScheduledExecutor();
			ScopedResource<ScheduledExecutorService> resource = ScopedResource.managed(scheduledExecutor);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(resource)
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.build();

			task.enable();
			task.close();

			assertThat(scheduledExecutor.isShutdown(), is(true));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldRetryCancellationOnDisableWhenRetryIsConfigured() throws Exception {
			int retryAttempts = 3;

			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(scheduledFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doReturn(false).when(scheduledFuture).cancel(anyBoolean());

			ScopedResource<ScheduledExecutorService> resource = ScopedResource.unmanaged(scheduledExecutor);

			Retry retry = Retry.of(WaitCounter.of(retryAttempts, Duration.ofMillis(1)));

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(resource)
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.taskCancelRetry(retry)
					.build();

			task.enable();
			task.disable();

			try (task) {
				verify(scheduledFuture, times(retryAttempts)).cancel(anyBoolean());
			}
		}

		@Test
		@SuppressWarnings("resource")
		void shouldRetryCancellationOnCloseWhenRetryIsConfigured() throws Exception {
			int retryAttempts = 3;

			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(scheduledFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doReturn(false).when(scheduledFuture).cancel(anyBoolean());

			ScopedResource<ScheduledExecutorService> resource = ScopedResource.managed(scheduledExecutor);

			Retry retry = Retry.of(WaitCounter.of(retryAttempts, Duration.ofMillis(10)));

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(resource)
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.taskCancelRetry(retry)
					.build();

			task.enable();
			task.close();

			verify(scheduledFuture, times(retryAttempts)).cancel(anyBoolean());
			verify(scheduledExecutor, times(1)).shutdownNow();
			verify(scheduledExecutor, never()).awaitTermination(anyLong(), any(TimeUnit.class));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldUseConfiguredAwaitTermination() throws Exception {
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(scheduledFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doReturn(false).when(scheduledFuture).cancel(anyBoolean());

			ScopedResource<ScheduledExecutorService> resource = ScopedResource.managed(scheduledExecutor);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(resource)
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.terminationTimeout(DELAY)
					.build();

			task.enable();
			task.close();

			verify(scheduledExecutor, times(1)).shutdownNow();
			verify(scheduledExecutor, times(1)).awaitTermination(DELAY.toMillis(), TimeUnit.MILLISECONDS);
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotCallAwaitTerminationWhenTimeoutIsZero() throws Exception {
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(scheduledFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doReturn(false).when(scheduledFuture).cancel(anyBoolean());

			ScopedResource<ScheduledExecutorService> resource = ScopedResource.managed(scheduledExecutor);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(resource)
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.terminationTimeout(Duration.ZERO)
					.build();

			task.enable();
			task.close();

			verify(scheduledExecutor, times(1)).shutdownNow();
			verify(scheduledExecutor, never()).awaitTermination(anyLong(), any(TimeUnit.class));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotCancelWhenScheduledFutureIsAlreadyDone() throws Exception {
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(scheduledFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doReturn(true).when(scheduledFuture).isDone();

			ScopedResource<ScheduledExecutorService> resource = ScopedResource.unmanaged(scheduledExecutor);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(resource)
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.build();

			task.enable();
			task.disable();

			try (task) {
				verify(scheduledFuture, never()).cancel(anyBoolean());
			}
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotRetryCancellationOnDisableWhenRetryIsNotConfigured() throws Exception {
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(scheduledFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doReturn(false).when(scheduledFuture).cancel(anyBoolean());

			ScopedResource<ScheduledExecutorService> resource = ScopedResource.managed(scheduledExecutor);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(resource)
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.build();

			task.enable();
			task.disable();

			try (task) {
				verify(scheduledFuture, times(1)).cancel(anyBoolean());
			}
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotRetryCancellationOnCloseWhenRetryIsNotConfigured() throws Exception {
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(scheduledFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doReturn(false).when(scheduledFuture).cancel(anyBoolean());

			ScopedResource<ScheduledExecutorService> resource = ScopedResource.managed(scheduledExecutor);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(resource)
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.build();

			task.enable();
			task.close();

			verify(scheduledFuture, times(1)).cancel(anyBoolean());
			verify(scheduledExecutor, times(1)).shutdownNow();
		}

		@Test
		@SuppressWarnings("resource")
		void shouldInterruptTaskOnCancelWhenInterruptOnCancelIsTrue() throws Exception {
			AtomicInteger counter = new AtomicInteger(0);
			CountDownLatch latch = new CountDownLatch(1);
			CountDownLatch taskDisableLatch = new CountDownLatch(1);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(() -> {
						if (counter.incrementAndGet() == 1) {
							// first execution, disable only on the next execution to ensure the task
							// is scheduled and running when disable is called
						} else {
							taskDisableLatch.countDown();
							while (!Thread.currentThread().isInterrupted()) {
								Threads.safeSleep(Duration.ofMillis(10));
							}
							latch.countDown();
							// preserve interrupt status
							Thread.currentThread().interrupt();
						}
					})
					.nextDelay(() -> Duration.ofMillis(10))
					.interruptOnCancel(true)
					.build();

			Thread.ofVirtual().start(() -> {
				Threads.safeWait(taskDisableLatch);
				task.disable();
			});

			task.enable();

			boolean interrupted = latch.await(5, TimeUnit.SECONDS);
			task.close();

			assertThat(interrupted, is(true));
			assertThat(Thread.currentThread().isInterrupted(), is(false));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldRescheduleMultipleTimesAndCloseAllFinishedTasks() throws Exception {
			int executionCount = 3;
			AtomicInteger counter = new AtomicInteger();
			CountDownLatch latch = new CountDownLatch(executionCount);
			CountDownLatch disableLatch = new CountDownLatch(1);

			ScopedResource<ScheduledExecutorService> scheduler = scheduler();

			ScheduledExecutorService scheduledExecutor = spy(scheduler.unwrap());
			List<ScheduledFuture<?>> scheduledFutures = new CopyOnWriteArrayList<>();

			ReentrantLock scheduleLock = new ReentrantLock();
			// spy() takes about 10x more time to execute the real method, so we need to ensure that the scheduling
			// is synchronized to avoid the test taking too long due to the scheduling delays
			doAnswer(invocation -> {
				scheduleLock.lock();
				try {
					ScheduledFuture<?> scheduledFuture = (ScheduledFuture<?>) invocation.callRealMethod();
					scheduledFuture = spy(scheduledFuture);
					scheduledFutures.add(scheduledFuture);
					return scheduledFuture;
				} finally {
					scheduleLock.unlock();
				}
			}).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS));

			ScopedResource<ScheduledExecutorService> resource = ScopedResource.unmanaged(scheduledExecutor);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(getTaskName())
					.scheduler(resource)
					.task(() -> {
						counter.incrementAndGet();
						LOGGER.info("Executing task, execution count: {}", counter.get());
						latch.countDown();
						if (latch.getCount() == 0) {
							Threads.safeWait(disableLatch);
						}
					})
					.nextDelay(Duration.ofMillis(10))
					.minDelay(Duration.ofMillis(10))
					.logger(LOGGER)
					.build();
			task.enable();

			Thread.ofVirtual().name("disable-task").start(() -> {
				Threads.safeWait(latch);
				task.disable();
				disableLatch.countDown();
			});

			boolean completed = disableLatch.await(5, TimeUnit.SECONDS);
			task.close();
			executor.close();

			// execution 1 runs on the enable thread and schedules future 1
			// execution 2 runs on the scheduler thread, schedules future 2, and may cancel future 1 on publish when still pending
			// execution 3 runs, then disable() cancels the scheduled future and skips further scheduling
			assertThat(scheduledFutures.size(), is(executionCount - 1));

			// 1. both futures are spied instances returned from executor.schedule(...)
			// 2. publishing a newer future or calling disable() cancels an older one, so at least one must be marked cancelled
			// 3. any future not marked cancelled must not have had cancel() called on it by the task
			ScheduledFuture<?> cancelledFuture = scheduledFutures.stream()
					.filter(Future::isCancelled)
					.findFirst()
					.orElse(null);
			assertNotNull(cancelledFuture);
			verify(cancelledFuture, atLeastOnce()).cancel(anyBoolean());

			List<ScheduledFuture<?>> notCancelledFutures = scheduledFutures.stream()
					.filter(Predicates.not(Future::isCancelled))
					.toList();
			for (ScheduledFuture<?> notCancelledFuture : notCancelledFutures) {
				verify(notCancelledFuture, never()).cancel(anyBoolean());
			}

			assertThat(completed, is(true));
			assertThat(counter.get(), equalTo(executionCount));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldCancelTaskIfDisabledAfterSettingReference() throws Exception {
			CountDownLatch taskIsSet = new CountDownLatch(1);
			CountDownLatch continueScheduling = new CountDownLatch(1);
			CountDownLatch cancelAttempted = new CountDownLatch(1);

			ScheduledExecutorService mockExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> mockFuture = mock(ScheduledFuture.class);
			doAnswer(invocation -> {
				LOGGER.info("cancel() called on mock future");
				cancelAttempted.countDown();
				return true;
			}).when(mockFuture).cancel(anyBoolean());
			doAnswer(invocation -> {
				LOGGER.info("schedule() called on mock executor");
				return mockFuture;
			}).when(mockExecutor).schedule(any(Runnable.class), anyLong(), any());

			LoggerAdapter spyLogger = mock(LoggerAdapter.class);
			doAnswer(invocation -> {
				LOGGER.info("Scheduled new task, taskIsSet: {}", taskIsSet.getCount());
				taskIsSet.countDown();
				continueScheduling.await();
				return null;
			}).when(spyLogger).debug(startsWith("[{}] Scheduled new task"), any(), any());
			doAnswer(invocation -> {
				LOGGER.info("disable() called on task");
				return null;
			}).when(spyLogger).debug(startsWith("[{}] Task was disabled during scheduling"), any());

			ReschedulingTask task = ReschedulingTask.builder()
					.name("test-task")
					.scheduler(ScopedResource.unmanaged(mockExecutor))
					.task(() -> {
						LOGGER.info("Running task");
					})
					.nextDelay(Duration.ofMillis(500))
					.logger(spyLogger)
					.build();

			Thread.ofVirtual().start(task::enable);
			taskIsSet.await(5, TimeUnit.SECONDS);

			task.disable();

			continueScheduling.countDown();
			cancelAttempted.await(5, TimeUnit.SECONDS);

			verify(spyLogger, timeout(1000)).debug("[{}] Task was disabled during scheduling.", "test-task");
			verify(spyLogger, timeout(1000)).debug(startsWith("[{}] Cancelling orphaned task."), eq("test-task"));
			verify(mockFuture).cancel(anyBoolean());
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotCancelTaskIfEnabledBackAfterDisabled() throws Exception {
			CountDownLatch firstTaskIsSet = new CountDownLatch(1);
			CountDownLatch secondTaskIsSet = new CountDownLatch(1);
			CountDownLatch continueScheduling = new CountDownLatch(1);
			CountDownLatch disableCalled = new CountDownLatch(1);
			CountDownLatch enableCalled = new CountDownLatch(1);

			ScheduledExecutorService mockExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> mockFuture1 = mock(ScheduledFuture.class);
			ScheduledFuture<?> mockFuture2 = mock(ScheduledFuture.class);
			doAnswer(invocation -> {
				LOGGER.info("1 - schedule() called on mock executor");
				return mockFuture1;
			}).doAnswer(invocation -> {
				LOGGER.info("2 - schedule() called on mock executor");
				return mockFuture2;
			}).when(mockExecutor).schedule(any(Runnable.class), anyLong(), any());

			LoggerAdapter spyLogger = mock(LoggerAdapter.class);
			doAnswer(invocation -> {
				LOGGER.info("Scheduled new task firstTask: {}, secondTask: {}, continueScheduling: {}",
						firstTaskIsSet.getCount(), secondTaskIsSet.getCount(), continueScheduling.getCount());
				if (firstTaskIsSet.getCount() > 0) {
					firstTaskIsSet.countDown();
				} else {
					secondTaskIsSet.countDown();
				}
				continueScheduling.await();
				return null;
			}).when(spyLogger).debug(startsWith("[{}] Scheduled new task"), any(), any());

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(ScopedResource.unmanaged(mockExecutor))
					.task(() -> {
						// empty task
					})
					.nextDelay(Duration.ofMillis(500))
					.logger(spyLogger)
					.build();

			doAnswer(invocation -> {
				LOGGER.info("disable() called on task");
				disableCalled.countDown();
				enableCalled.await();
				return null;
			}).when(spyLogger).debug(startsWith("[{}] Task was disabled during scheduling"), any());

			Thread.ofVirtual().start(task::enable);
			firstTaskIsSet.await(5, TimeUnit.SECONDS);

			task.disable();

			continueScheduling.countDown();
			disableCalled.await(5, TimeUnit.SECONDS);

			task.enable();
			secondTaskIsSet.await(5, TimeUnit.SECONDS);
			enableCalled.countDown();

			task.close();

			verify(spyLogger, timeout(1000)).debug("[{}] New task was already scheduled, cancelling not needed.", TASK_NAME);
			// a later publish may still supersede and cancel the earlier scheduled future
			verify(mockFuture2).cancel(anyBoolean());
		}
	}

	@Nested
	class DoneTests {

		@Test
		void shouldReturnTrueOnIsDoneForDoneTask() {
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(true).when(scheduledFuture).isDone();

			boolean isDone = ReschedulingTask.isDone(scheduledFuture);

			assertThat(isDone, is(true));
		}

		@Test
		void shouldReturnFalseOnIsDoneForNotDoneTask() {
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(false).when(scheduledFuture).isDone();

			boolean isDone = ReschedulingTask.isDone(scheduledFuture);

			assertThat(isDone, is(false));
		}

		@Test
		void shouldReturnTrueOnIsDoneForNullFuture() {
			boolean isDone = ReschedulingTask.isDone(null);

			assertThat(isDone, is(true));
		}

		@Test
		void shouldReturnFalseOnIsNotDoneForDoneTask() {
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(true).when(scheduledFuture).isDone();

			boolean isNotDone = ReschedulingTask.isNotDone(scheduledFuture);

			assertThat(isNotDone, is(false));
		}

		@Test
		void shouldReturnTrueOnIsNotDoneForNotDoneTask() {
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(false).when(scheduledFuture).isDone();

			boolean isNotDone = ReschedulingTask.isNotDone(scheduledFuture);

			assertThat(isNotDone, is(true));
		}

		@Test
		void shouldReturnFalseOnIsNotDoneForNullFuture() {
			boolean isNotDone = ReschedulingTask.isNotDone(null);

			assertThat(isNotDone, is(false));
		}
	}

	@Nested
	class ExecutionWrapperTests {

		@Test
		@SuppressWarnings("resource")
		void shouldExecuteTaskAndHandleExceptions() throws Exception {
			int executionCount = 3;

			AtomicInteger wrapperCounter = new AtomicInteger();
			AtomicInteger executionCounter = new AtomicInteger();

			CountDownLatch latch = new CountDownLatch(executionCount);
			CountDownLatch disableLatch = new CountDownLatch(1);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(() -> {
						int executions = executionCounter.incrementAndGet();
						LOGGER.info("Executing task, execution count: {}", executions);
						latch.countDown();
						if (executions == executionCount) {
							Threads.safeWait(disableLatch);
						}
					})
					.wrap(wrapped -> () -> transaction("test-transaction", wrapped, wrapperCounter))
					.nextDelay(() -> Duration.ofMillis(10))
					.minDelay(Duration.ofMillis(10))
					.logger(LOGGER)
					.build();
			task.enable();

			Thread.ofVirtual().start(() -> {
				Threads.safeWait(latch);
				task.disable();
				disableLatch.countDown();
			});

			boolean executed = disableLatch.await(5, TimeUnit.SECONDS);
			task.close();

			assertThat(executed, is(true));
			assertThat(executionCounter.get(), is(wrapperCounter.get()));
			assertThat(executionCounter.get(), is(executionCount));
		}

		private static <T> T transaction(final String name, final Supplier<T> supplier, final AtomicInteger counter) {
			counter.incrementAndGet();
			try {
				LOGGER.info("Starting transaction '{}'", name);
				T result = supplier.get();
				LOGGER.info("Transaction '{}' completed successfully", name);
				return result;
			} catch (Exception e) {
				LOGGER.error("Transaction '{}' failed", name, e);
				throw e;
			}
		}
	}

	@Nested
	class LoggingTests {

		@Test
		@SuppressWarnings("resource")
		void shouldEnableAndDisableTaskAndLogExecution() throws InterruptedException {
			int executionCount = 3;

			CountDownLatch latch = new CountDownLatch(executionCount);

			LoggerAdapter logger = mock(LoggerAdapter.class);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(latch::countDown)
					.nextDelay(() -> DELAY)
					.minDelay(Duration.ofMillis(10))
					.logger(logger)
					.build();
			task.enable();

			boolean executed = latch.await(1, TimeUnit.SECONDS);

			task.disable();

			assertThat(executed, is(true));
			verify(logger).debug("[{}] Enabling rescheduling task.", TASK_NAME);
			verify(logger, atLeast(executionCount - 1)).debug("[{}] Scheduling next execution in {}ms.", TASK_NAME, DELAY.toMillis());
			verify(logger).debug("[{}] Disabling rescheduling task.", TASK_NAME);
		}

		@Test
		@SuppressWarnings("resource")
		void shouldLogWhenCancellingScheduledTask() {
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(scheduledFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doReturn(true).when(scheduledFuture).cancel(anyBoolean());
			LoggerAdapter logger = mock(LoggerAdapter.class);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(ScopedResource.unmanaged(scheduledExecutor))
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.logger(logger)
					.build();

			task.enable();
			task.disable();

			verify(logger).debug(eq("[{}] Scheduled new task: {}."), eq(TASK_NAME), any());
			verify(logger).debug(eq("[{}] Called cancel scheduled task: {}."), eq(TASK_NAME), any());
			verify(logger).debug(eq("[{}] Attempting to cancel scheduled task: {}."), eq(TASK_NAME), any());
			verify(scheduledFuture).cancel(anyBoolean());
		}

		@Test
		@SuppressWarnings("resource")
		void shouldLogScheduledNewTaskWhenNextExecutionIsScheduled() {
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			doReturn(scheduledFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			LoggerAdapter logger = mock(LoggerAdapter.class);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(ScopedResource.unmanaged(scheduledExecutor))
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.logger(logger)
					.build();

			task.enable();

			verify(logger).debug("[{}] Scheduling next execution in {}ms.", TASK_NAME, Duration.ofSeconds(5).toMillis());
			verify(logger).debug(eq("[{}] Scheduled new task: {}."), eq(TASK_NAME), any());
		}

		@Test
		@SuppressWarnings("resource")
		void shouldLogWhenReplacingPreviouslyScheduledTaskWithNewOne() {
			ScheduledFuture<?> future1 = mock(ScheduledFuture.class);
			ScheduledFuture<?> future2 = mock(ScheduledFuture.class);
			doReturn(true).when(future1).cancel(anyBoolean());
			doReturn(false).when(future1).isDone();
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			doReturn(future1).doReturn(future2).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any());

			LoggerAdapter logger = mock(LoggerAdapter.class);
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(ScopedResource.unmanaged(scheduledExecutor))
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.logger(logger)
					.build();

			task.enable();

			Method scheduleNextMethod = Methods.getOneDeclared("scheduleNext", ReschedulingTask.class);
			Methods.IgnoreAccess.invoke(scheduleNextMethod, task);

			verify(logger).debug(eq("[{}] Replacing previously scheduled task with a new one: cancelling {}."), eq(TASK_NAME),
					any());
		}

		@Test
		@SuppressWarnings("resource")
		void shouldLogWhenTaskWasDisabledDuringSchedulingAndOrphanIsCancelled() throws Exception {
			CountDownLatch taskIsSet = new CountDownLatch(1);
			CountDownLatch continueScheduling = new CountDownLatch(1);

			ScheduledExecutorService mockExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> mockFuture = mock(ScheduledFuture.class);
			doReturn(true).when(mockFuture).cancel(anyBoolean());
			doReturn(mockFuture).when(mockExecutor).schedule(any(Runnable.class), anyLong(), any());

			LoggerAdapter logger = mock(LoggerAdapter.class);
			doAnswer(invocation -> {
				taskIsSet.countDown();
				continueScheduling.await();
				return null;
			}).when(logger).debug(startsWith("[{}] Scheduled new task"), any(), any());

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(ScopedResource.unmanaged(mockExecutor))
					.task(Runnables.doNothing())
					.nextDelay(Duration.ofMillis(500))
					.logger(logger)
					.build();

			Thread.ofVirtual().start(task::enable);
			taskIsSet.await(5, TimeUnit.SECONDS);
			task.disable();
			continueScheduling.countDown();

			verify(logger, timeout(1000)).debug("[{}] Task was disabled during scheduling.", TASK_NAME);
			verify(logger, timeout(1000)).debug(startsWith("[{}] Cancelling orphaned task."), eq(TASK_NAME));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldLogWhenNewTaskWasAlreadyScheduledCancellingNotNeeded() throws Exception {
			CountDownLatch firstTaskIsSet = new CountDownLatch(1);
			CountDownLatch secondTaskIsSet = new CountDownLatch(1);
			CountDownLatch continueScheduling = new CountDownLatch(1);
			CountDownLatch disableCalled = new CountDownLatch(1);
			CountDownLatch enableCalled = new CountDownLatch(1);

			ScheduledExecutorService mockExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> mockFuture1 = mock(ScheduledFuture.class);
			ScheduledFuture<?> mockFuture2 = mock(ScheduledFuture.class);
			doReturn(mockFuture1).doReturn(mockFuture2).when(mockExecutor).schedule(any(Runnable.class), anyLong(), any());

			LoggerAdapter logger = mock(LoggerAdapter.class);
			doAnswer(invocation -> {
				if (firstTaskIsSet.getCount() > 0) {
					firstTaskIsSet.countDown();
				} else {
					secondTaskIsSet.countDown();
				}
				continueScheduling.await();
				return null;
			}).when(logger).debug(startsWith("[{}] Scheduled new task"), any(), any());
			doAnswer(invocation -> {
				disableCalled.countDown();
				enableCalled.await();
				return null;
			}).when(logger).debug(startsWith("[{}] Task was disabled during scheduling"), any());

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(ScopedResource.unmanaged(mockExecutor))
					.task(Runnables.doNothing())
					.nextDelay(Duration.ofMillis(500))
					.logger(logger)
					.build();

			Thread.ofVirtual().start(task::enable);
			firstTaskIsSet.await(5, TimeUnit.SECONDS);
			task.disable();
			continueScheduling.countDown();
			disableCalled.await(5, TimeUnit.SECONDS);
			task.enable();
			secondTaskIsSet.await(5, TimeUnit.SECONDS);
			enableCalled.countDown();
			task.close();

			verify(logger, timeout(1000)).debug("[{}] Task was disabled during scheduling.", TASK_NAME);
			verify(logger, timeout(1000)).debug("[{}] New task was already scheduled, cancelling not needed.", TASK_NAME);
		}

		@Test
		@SuppressWarnings("resource")
		void shouldLogWhenSkippingExecutionBecauseTaskIsDisabled() {
			Holder<ReschedulingTask> taskHolder = Holder.empty();

			LoggerAdapter logger = mock(LoggerAdapter.class);
			doAnswer(invocation -> {
				// we disable before the execute is called
				return taskHolder.get().disable();
			}).when(logger).debug(eq("[{}] Enabling rescheduling task."), any(Object[].class));

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.logger(logger)
					.build();
			taskHolder.set(task);

			task.enable();

			verify(logger).debug("[{}] Scheduler is disabled, skipping execution.", TASK_NAME);
		}

		@Test
		@SuppressWarnings("resource")
		void shouldLogWhenSkippingSchedulingBecauseTaskIsDisabled() {
			LoggerAdapter logger = mock(LoggerAdapter.class);
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.logger(logger)
					.build();

			Method scheduleNextMethod = Methods.getOneDeclared("scheduleNext", ReschedulingTask.class);
			Methods.IgnoreAccess.invoke(scheduleNextMethod, task);

			verify(logger).debug("[{}] Scheduler is disabled, skipping scheduling next execution.", TASK_NAME);
			assertThat(task.isScheduled(), is(false));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldLogErrorWhenTaskExecutionFails() {
			IllegalStateException exception = new IllegalStateException("test failure");
			LoggerAdapter logger = mock(LoggerAdapter.class);
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(() -> {
						throw exception;
					})
					.nextDelay(() -> Duration.ofHours(1))
					.logger(logger)
					.build();

			task.enable();
			task.disable();

			verify(logger).error("[{}] Error during task execution.", TASK_NAME, exception);
		}

	}

	@Nested
	class ConcurrentSchedulingTests {

		@Test
		@Timeout(10)
		@SuppressWarnings("resource")
		void shouldNotStartAnotherExecutionWhenReenabledWhileRunning() throws Exception {
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> future = mock(ScheduledFuture.class);
			doReturn(future).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));

			CountDownLatch started = new CountDownLatch(1);
			CountDownLatch finish = new CountDownLatch(1);
			CountDownLatch ended = new CountDownLatch(1);
			AtomicInteger executions = new AtomicInteger();

			ReschedulingTask task = ReschedulingTask.builder()
					.scheduler(ScopedResource.unmanaged(scheduledExecutor))
					.task(() -> {
						if (1 == executions.incrementAndGet()) {
							started.countDown();
							Threads.safeWait(finish);
							ended.countDown();
						}
					})
					.nextDelay(Duration.ofHours(1))
					.build();

			try (task; var workers = Executors.newVirtualThreadPerTaskExecutor()) {
				try {
					Future<Boolean> enabling = workers.submit(task::enable);
					assertThat(started.await(5, TimeUnit.SECONDS), is(true));
					assertThat(task.disable(), is(true));
					assertThat(task.enable(), is(true));
					assertThat(executions.get(), is(1));
					verify(scheduledExecutor, never()).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));

					finish.countDown();
					assertThat(enabling.get(5, TimeUnit.SECONDS), is(true));
					verify(scheduledExecutor).schedule(any(Runnable.class), eq(Duration.ofHours(1).toMillis()), eq(TimeUnit.MILLISECONDS));
					assertThat(task.isScheduled(), is(true));
				} finally {
					finish.countDown();
				}
			}
			Threads.safeWait(ended);
		}

		@Test
		@SuppressWarnings("resource")
		void shouldIgnoreObsoleteCallbackAfterReenableWhenCancellationFails() throws Exception {
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> firstFuture = mock(ScheduledFuture.class);
			ScheduledFuture<?> nextFuture = mock(ScheduledFuture.class);
			AtomicReference<Runnable> obsoleteCallback = new AtomicReference<>();
			doAnswer(invocation -> {
				obsoleteCallback.set(invocation.getArgument(0));
				return firstFuture;
			}).doReturn(nextFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doReturn(false).when(firstFuture).cancel(anyBoolean());
			doReturn(true).when(nextFuture).cancel(anyBoolean());

			AtomicInteger executions = new AtomicInteger();
			try (ReschedulingTask task = ReschedulingTask.builder()
					.scheduler(ScopedResource.unmanaged(scheduledExecutor))
					.task(executions::incrementAndGet)
					.nextDelay(DELAY)
					.build()) {
				assertThat(task.enable(), is(true));
				assertThat(task.disable(), is(true));
				verify(firstFuture).cancel(anyBoolean());

				assertThat(task.enable(), is(true));
				assertThat(executions.get(), is(2));
				assertThat(task.isScheduled(), is(true));

				// Cancellation failed, so the callback from the previous activation may still run.
				obsoleteCallback.get().run();

				assertThat(executions.get(), is(2));
				assertThat(task.isEnabled(), is(true));
				assertThat(task.isScheduled(), is(true));
				verify(scheduledExecutor, times(2)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
				verify(nextFuture, never()).cancel(anyBoolean());
			}
		}

		@Test
		@SuppressWarnings("resource")
		void shouldPreserveSuccessorWhenFutureReferenceReturnsToNullDuringPublication() throws Exception {
			CountDownLatch firstSchedulingStarted = new CountDownLatch(1);
			CountDownLatch finishFirstScheduling = new CountDownLatch(1);
			CountDownLatch thirdSchedulingStarted = new CountDownLatch(1);
			CountDownLatch finishThirdScheduling = new CountDownLatch(1);
			AtomicReference<Runnable> firstCallback = new AtomicReference<>();
			AtomicReference<Runnable> secondCallback = new AtomicReference<>();

			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> firstFuture = mock(ScheduledFuture.class);
			ScheduledFuture<?> secondFuture = mock(ScheduledFuture.class);
			ScheduledFuture<?> thirdFuture = mock(ScheduledFuture.class);
			doReturn(true).when(thirdFuture).cancel(anyBoolean());

			doAnswer(invocation -> {
				firstCallback.set(invocation.getArgument(0));
				firstSchedulingStarted.countDown();
				assertThat(finishFirstScheduling.await(5, TimeUnit.SECONDS), is(true));
				return firstFuture;
			}).doAnswer(invocation -> {
				secondCallback.set(invocation.getArgument(0));
				return secondFuture;
			}).doAnswer(invocation -> {
				thirdSchedulingStarted.countDown();
				assertThat(finishThirdScheduling.await(5, TimeUnit.SECONDS), is(true));
				return thirdFuture;
			}).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));

			AtomicInteger executions = new AtomicInteger();
			ReschedulingTask task = ReschedulingTask.builder()
					.scheduler(ScopedResource.unmanaged(scheduledExecutor))
					.task(executions::incrementAndGet)
					.nextDelay(DELAY)
					.build();

			try (task; var workers = Executors.newVirtualThreadPerTaskExecutor()) {
				try {
					Future<Boolean> enabling = workers.submit(task::enable);
					assertThat(firstSchedulingStarted.await(5, TimeUnit.SECONDS), is(true));

					// Publish the second future while the first submission has not returned.
					workers.submit(firstCallback.get()).get(5, TimeUnit.SECONDS);
					doReturn(true).when(firstFuture).isDone();
					assertThat(task.isScheduled(), is(true));

					// The second callback detaches its future and starts submitting the third.
					Future<?> executing = workers.submit(secondCallback.get());
					assertThat(thirdSchedulingStarted.await(5, TimeUnit.SECONDS), is(true));
					assertThat(task.isNotScheduled(), is(true));

					// The reference has changed from null to the second future and back to null.
					finishFirstScheduling.countDown();
					assertThat(enabling.get(5, TimeUnit.SECONDS), is(true));

					// The third future must survive publication of the obsolete first future.
					finishThirdScheduling.countDown();
					executing.get(5, TimeUnit.SECONDS);
					doReturn(true).when(secondFuture).isDone();

					assertThat(executions.get(), is(3));
					verify(scheduledExecutor, times(3)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
					verify(thirdFuture, never()).cancel(anyBoolean());
					assertThat(task.isScheduled(), is(true));

					assertThat(task.disable(), is(true));
					verify(thirdFuture).cancel(anyBoolean());
				} finally {
					finishFirstScheduling.countDown();
					finishThirdScheduling.countDown();
				}
			}
		}

		@Test
		@SuppressWarnings("resource")
		void shouldPreserveNewerFutureWhenCallbackRunsBeforePublication() throws Exception {
			CountDownLatch firstSchedulingStarted = new CountDownLatch(1);
			CountDownLatch finishFirstScheduling = new CountDownLatch(1);
			AtomicReference<Runnable> callback = new AtomicReference<>();

			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> firstFuture = mock(ScheduledFuture.class);
			ScheduledFuture<?> nextFuture = mock(ScheduledFuture.class);
			doReturn(true).when(firstFuture).cancel(anyBoolean());
			doReturn(true).when(nextFuture).cancel(anyBoolean());
			doAnswer(invocation -> {
				callback.set(invocation.getArgument(0));
				firstSchedulingStarted.countDown();
				assertThat(finishFirstScheduling.await(5, TimeUnit.SECONDS), is(true));
				return firstFuture;
			}).doReturn(nextFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));

			AtomicInteger executions = new AtomicInteger();
			ReschedulingTask task = ReschedulingTask.builder()
					.scheduler(ScopedResource.unmanaged(scheduledExecutor))
					.task(executions::incrementAndGet)
					.nextDelay(DELAY)
					.build();

			try (task; var workers = Executors.newVirtualThreadPerTaskExecutor()) {
				try {
					Future<Boolean> enabling = workers.submit(task::enable);
					assertThat(firstSchedulingStarted.await(5, TimeUnit.SECONDS), is(true));

					// complete the callback and its successor submission before the original future is published
					workers.submit(callback.get()).get(5, TimeUnit.SECONDS);
					assertThat(executions.get(), is(2));
					assertThat(task.isScheduled(), is(true));

					finishFirstScheduling.countDown();
					assertThat(enabling.get(5, TimeUnit.SECONDS), is(true));
					assertThat(task.isEnabled(), is(true));

					verify(scheduledExecutor, times(2)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
					verify(nextFuture, never()).cancel(anyBoolean());

					assertThat(task.disable(), is(true));
					verify(nextFuture).cancel(anyBoolean());
					assertThat(task.isNotScheduled(), is(true));
				} finally {
					finishFirstScheduling.countDown();
				}
			}
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotCancelCurrentFutureDuringNormalRescheduling() {
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> first = mock(ScheduledFuture.class);
			ScheduledFuture<?> second = mock(ScheduledFuture.class);
			AtomicReference<Runnable> callback = new AtomicReference<>();
			doAnswer(invocation -> {
				callback.set(invocation.getArgument(0));
				return first;
			}).doReturn(second).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));

			ReschedulingTask task = ReschedulingTask.builder()
					.scheduler(ScopedResource.unmanaged(scheduledExecutor))
					.task(Runnables.doNothing())
					.nextDelay(DELAY)
					.interruptOnCancel(true)
					.build();

			task.enable();
			callback.get().run();

			verify(first, never()).cancel(anyBoolean());
			verify(second, never()).cancel(anyBoolean());
			assertThat(task.isScheduled(), is(true));

			task.disable();
			verify(second).cancel(true);
		}

		@Test
		@SuppressWarnings("resource")
		void shouldKeepConcurrentEnableWhenPreviousDisableHasNotDetachedFuture() throws Exception {
			CountDownLatch disablingStarted = new CountDownLatch(1);
			CountDownLatch finishDisabling = new CountDownLatch(1);

			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> firstFuture = mock(ScheduledFuture.class);
			ScheduledFuture<?> nextFuture = mock(ScheduledFuture.class);
			doReturn(firstFuture).doReturn(nextFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doReturn(true).when(firstFuture).cancel(anyBoolean());
			doReturn(true).when(nextFuture).cancel(anyBoolean());

			LoggerAdapter logger = mock(LoggerAdapter.class);
			doAnswer(invocation -> {
				disablingStarted.countDown();
				assertThat(finishDisabling.await(5, TimeUnit.SECONDS), is(true));
				return null;
			}).when(logger).debug("[{}] Disabling rescheduling task.", TASK_NAME);

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(ScopedResource.unmanaged(scheduledExecutor))
					.task(Runnables.doNothing())
					.nextDelay(Duration.ofHours(1))
					.logger(logger)
					.build();

			try (task; var workers = Executors.newVirtualThreadPerTaskExecutor()) {
				try {
					assertThat(task.enable(), is(true));
					Future<Boolean> disabling = workers.submit(task::disable);
					assertThat(disablingStarted.await(5, TimeUnit.SECONDS), is(true));
					assertThat(task.isDisabled(), is(true));

					// complete the new activation before the earlier disable detaches its future
					Future<Boolean> enabling = workers.submit(task::enable);
					assertThat(enabling.get(5, TimeUnit.SECONDS), is(true));
					assertThat(task.isScheduled(), is(true));

					finishDisabling.countDown();
					assertThat(disabling.get(5, TimeUnit.SECONDS), is(true));

					assertThat(task.isEnabled(), is(true));
					assertThat(task.isScheduled(), is(true));
					verify(scheduledExecutor, times(2)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
					verify(nextFuture, never()).cancel(anyBoolean());
				} finally {
					finishDisabling.countDown();
				}
			}
		}

		@Test
		@SuppressWarnings("resource")
		void shouldKeepConcurrentEnableWhenPreviousDisableFinishesCancellation() throws Exception {
			CountDownLatch cancellationStarted = new CountDownLatch(1);
			CountDownLatch finishCancellation = new CountDownLatch(1);
			CountDownLatch refreshStarted = new CountDownLatch(1);
			CountDownLatch finishRefresh = new CountDownLatch(1);

			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> firstFuture = mock(ScheduledFuture.class);
			ScheduledFuture<?> nextFuture = mock(ScheduledFuture.class);
			doReturn(firstFuture).doReturn(nextFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			doAnswer(invocation -> {
				cancellationStarted.countDown();
				assertThat(finishCancellation.await(5, TimeUnit.SECONDS), is(true));
				return true;
			}).when(firstFuture).cancel(anyBoolean());
			AtomicInteger executions = new AtomicInteger();
			Runnable refresh = mock(Runnable.class);
			doAnswer(invocation -> {
				if (executions.incrementAndGet() == 2) {
					refreshStarted.countDown();
					assertThat(finishRefresh.await(5, TimeUnit.SECONDS), is(true));
				}
				return null;
			}).when(refresh).run();

			ReschedulingTask task = ReschedulingTask.builder()
					.scheduler(ScopedResource.unmanaged(scheduledExecutor))
					.task(refresh)
					.nextDelay(Duration.ofHours(1))
					.build();

			try (task; var workers = Executors.newVirtualThreadPerTaskExecutor()) {
				try {
					task.enable();
					Future<Boolean> disabling = workers.submit(task::disable);
					assertThat(cancellationStarted.await(5, TimeUnit.SECONDS), is(true));
					Future<Boolean> enabling = workers.submit(task::enable);
					assertThat(refreshStarted.await(5, TimeUnit.SECONDS), is(true));

					// finish the earlier disable while the new enable is still executing its initial refresh
					finishCancellation.countDown();
					assertThat(disabling.get(5, TimeUnit.SECONDS), is(true));
					finishRefresh.countDown();
					assertThat(enabling.get(5, TimeUnit.SECONDS), is(true));

					assertThat(task.isEnabled(), is(true));
					assertThat(task.isScheduled(), is(true));
					verify(scheduledExecutor, times(2)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
					verify(nextFuture, never()).cancel(anyBoolean());
				} finally {
					finishCancellation.countDown();
					finishRefresh.countDown();
				}
			}
		}

		@Test
		@SuppressWarnings("resource")
		void shouldCancelPreviouslyPublishedFutureWhenReschedulingWhileAnotherIsPending() {
			ScheduledFuture<?> future1 = mock(ScheduledFuture.class);
			ScheduledFuture<?> future2 = mock(ScheduledFuture.class);
			doReturn(true).when(future1).cancel(anyBoolean());
			doReturn(true).when(future2).cancel(anyBoolean());
			doReturn(false).when(future1).isDone();
			ScheduledExecutorService mockExecutor = mock(ScheduledExecutorService.class);
			doReturn(future1).doReturn(future2).when(mockExecutor).schedule(any(Runnable.class), anyLong(), any());

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(ScopedResource.unmanaged(mockExecutor))
					.task(Runnables.doNothing())
					.nextDelay(Duration.ofSeconds(5))
					.build();

			task.enable();

			Method scheduleNextMethod = Methods.getOneDeclared("scheduleNext", ReschedulingTask.class);
			Methods.IgnoreAccess.invoke(scheduleNextMethod, task);

			verify(future1).cancel(anyBoolean());
			verify(future2, never()).cancel(anyBoolean());
		}

		@Test
		@SuppressWarnings("resource")
		void shouldNotCancelScheduledTaskWhenReplacingWithTheSameFutureReference() {
			ScheduledFuture<?> future = mock(ScheduledFuture.class);
			ScheduledExecutorService mockExecutor = mock(ScheduledExecutorService.class);
			doReturn(future).when(mockExecutor).schedule(any(Runnable.class), anyLong(), any());

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(ScopedResource.unmanaged(mockExecutor))
					.task(Runnables.doNothing())
					.nextDelay(Duration.ofSeconds(5))
					.build();

			task.enable();

			Method scheduleNextMethod = Methods.getOneDeclared("scheduleNext", ReschedulingTask.class);
			Methods.IgnoreAccess.invoke(scheduleNextMethod, task);

			verify(future, never()).cancel(anyBoolean());
		}
	}

	@Nested
	class SchedulingWhileDisabledTests {

		@Test
		@SuppressWarnings("resource")
		void shouldCancelAndLogWhenTaskIsDisabledWhileSchedulingNext() {
			ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
			ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
			doReturn(true).when(scheduledFuture).cancel(anyBoolean());
			LoggerAdapter logger = mock(LoggerAdapter.class);
			AtomicReference<ReschedulingTask> taskReference = new AtomicReference<>();
			// disable the task right after the check at the beginning of scheduleNext
			doAnswer(invocation -> {
				taskReference.get().disable();
				return scheduledFuture;
			}).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(ScopedResource.unmanaged(scheduledExecutor))
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.logger(logger)
					.build();
			taskReference.set(task);

			task.enable();

			verify(logger).debug("[{}] Task was disabled during scheduling. Cancelling immediate orphan.", TASK_NAME);
			verify(scheduledFuture).cancel(anyBoolean());
			assertThat(task.isScheduled(), is(false));
		}
	}

	@Nested
	class ExecutionWrapperInvocationTests {

		@Test
		@SuppressWarnings("resource")
		void shouldRunTaskThroughExecutionWrapper() {
			AtomicInteger wrapperCounter = new AtomicInteger();
			AtomicInteger executionCounter = new AtomicInteger();

			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(executionCounter::incrementAndGet)
					.wrap(wrapped -> () -> {
						wrapperCounter.incrementAndGet();
						return wrapped.get();
					})
					.nextDelay(() -> Duration.ofHours(1))
					.build();

			task.enable();
			task.disable();

			assertThat(wrapperCounter.get(), is(1));
			assertThat(executionCounter.get(), is(1));
		}
	}

	@Nested
	class CancellationOutcomeTests {

		private final ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
		private final ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);

		@SuppressWarnings("resource")
		private ReschedulingTask managedTask(final LoggerAdapter logger) {
			doReturn(scheduledFuture).when(scheduledExecutor).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
			return ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(ScopedResource.managed(scheduledExecutor))
					.task(Runnables.doNothing())
					.nextDelay(() -> Duration.ofSeconds(5))
					.logger(logger)
					.build();
		}

		@Test
		@SuppressWarnings("resource")
		void shouldCloseSchedulerGracefullyWhenCancellationSucceeds() throws Exception {
			doReturn(true).when(scheduledFuture).cancel(anyBoolean());
			ReschedulingTask task = managedTask(LoggerAdapter.none());

			task.enable();
			task.close();

			verify(scheduledFuture).cancel(anyBoolean());
			verify(scheduledExecutor).close();
			verify(scheduledExecutor, never()).shutdownNow();
		}

		@Test
		@SuppressWarnings("resource")
		void shouldCloseSchedulerGracefullyWhenThereIsNoScheduledTask() throws Exception {
			ReschedulingTask task = managedTask(LoggerAdapter.none());

			task.close();

			verify(scheduledExecutor).close();
			verify(scheduledExecutor, never()).shutdownNow();
		}

		@Test
		@SuppressWarnings("resource")
		void shouldCloseSchedulerGracefullyWhenScheduledTaskIsAlreadyDone() throws Exception {
			doReturn(true).when(scheduledFuture).isDone();
			ReschedulingTask task = managedTask(LoggerAdapter.none());

			task.enable();
			task.close();

			verify(scheduledFuture, never()).cancel(anyBoolean());
			verify(scheduledExecutor).close();
			verify(scheduledExecutor, never()).shutdownNow();
		}

		@Test
		@SuppressWarnings("resource")
		void shouldShutdownSchedulerNowAndLogRemainingTasksWhenCancellationFails() throws Exception {
			doReturn(false).when(scheduledFuture).cancel(anyBoolean());
			doReturn(List.of(mock(Runnable.class))).when(scheduledExecutor).shutdownNow();
			LoggerAdapter logger = mock(LoggerAdapter.class);
			ReschedulingTask task = managedTask(logger);

			task.enable();
			task.close();

			verify(scheduledExecutor).shutdownNow();
			verify(scheduledExecutor, never()).close();
			verify(logger).warn("[{}] Scheduler closed with {} remaining tasks.", TASK_NAME, 1);
		}
	}

	@Nested
	class DebugInfoTests {

		@Test
		@SuppressWarnings("resource")
		void shouldReturnNotAvailableWhenDebugIsDisabled() {
			LoggerAdapter logger = mock(LoggerAdapter.class);
			doReturn(true).when(logger).isDisabled(LoggerAdapter.LoggingLevel.DEBUG);
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.logger(logger)
					.build();

			String info = task.debugInfo(mock(ScheduledFuture.class));

			assertThat(info, equalTo("N/A"));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldReturnHashCodeAndStateWhenDebugIsEnabled() {
			ScopedResource<ScheduledExecutorService> scheduler = scheduler();
			ScheduledFuture<?> future = scheduler.unwrap().schedule(Runnables.doNothing(), 1, TimeUnit.HOURS);
			LoggerAdapter logger = mock(LoggerAdapter.class);
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler)
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.logger(logger)
					.build();

			String info = task.debugInfo(future);

			assertThat(info, equalTo("hashCode:[" + future.hashCode() + "], state:[" + future.state() + "]"));
		}

		@Test
		@SuppressWarnings("resource")
		void shouldReturnNullValuesWhenDebugIsEnabledAndTaskIsNull() {
			LoggerAdapter logger = mock(LoggerAdapter.class);
			ReschedulingTask task = ReschedulingTask.builder()
					.name(TASK_NAME)
					.scheduler(scheduler())
					.task(Runnables.doNothing())
					.nextDelay(() -> DELAY)
					.logger(logger)
					.build();

			String info = task.debugInfo(null);

			assertThat(info, equalTo("hashCode:[null], state:[null]"));
		}
	}
}
