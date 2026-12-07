# SequentialTaskScheduler

## Purpose

Manage task lifecycle, sequential execution, scheduling, cancellation and scheduler ownership independently of task-specific scheduling policy. Used by `ReschedulingTask` for its initial and subsequent refreshes.

## Configuration

```java
SequentialTaskScheduler executor = SequentialTaskScheduler.builder()
        .scheduler(ScopedResource.unmanaged(scheduler))
        .taskCancelRetry(Retry.of(WaitCounter.of(3, Duration.ofMillis(100))))
        .interruptOnCancel(false)
        .build();
```

A scoped scheduler is required. Other options are optional:

| Option | Default |
| --- | --- |
| scheduler | Required |
| taskCancelRetry | Retry.noRetry() |
| interruptOnCancel | false |

Supply a managed scoped scheduler to transfer responsibility for shutdown, or an unmanaged scoped scheduler to retain external ownership.

## Lifecycle

```mermaid
stateDiagram-v2
    [*] --> DISABLED
    DISABLED --> ENABLED: enable
    ENABLED --> DISABLED: disable
    DISABLED --> CLOSED: close
    ENABLED --> CLOSED: close
```

The executor starts disabled. Closing is terminal. Enabling a closed executor throws IllegalStateException. The class implements the standard Java `Executor` interface. `execute(Runnable)` throws `RejectedExecutionException` if disabled or closed; `tryExecute(Runnable)` returns false instead. Delayed submissions through `schedule(Runnable, Duration)` also return false if disabled or closed. A true return means accepted, not guaranteed to execute: a waiting task may subsequently be replaced or discarded. The replacement policy also applies to the standard `Executor` method, so clients that require every submitted task to run (for example, independent `CompletableFuture` operations) should use a different executor.

## Sequential execution

At most one task owns execution at any time. Immediate submissions use the scheduler with zero delay. A busy executor retains only the latest waiting task. Immediate and delayed submissions share the same next-task slot.

```mermaid
sequenceDiagram
    participant A as Scheduler worker A
    participant E as SequentialTaskScheduler
    participant B as Submitting thread
    participant C as Scheduler worker B
    A->>E: callback A: claim ownership
    B->>E: execute B: schedule zero delay
    B->>E: execute C: replace B with C
    C->>E: callback C: mark eligible
    A->>E: finish A: claim C
    A->>A: run C outside lock
    A->>E: finish C: release ownership
```

Pending tasks run on the thread that owns execution, using an iterative loop rather than recursion. On normal completion, ownership transfers atomically to the next eligible task. On failure, waiting work is discarded and ownership is released. Exceptions are captured by the scheduler's future; submission does not wait for execution.

## Delayed execution

The delay is measured from submission. When the scheduler callback fires, the task becomes eligible. If another task owns execution, the eligible task waits until that execution completes. Replacing a delayed task invalidates its old callback, even when cancellation fails.

```mermaid
sequenceDiagram
    participant B as Submitting thread
    participant E as SequentialTaskScheduler
    participant S as Scheduler
    B->>E: schedule A (version 1)
    B->>E: schedule B (version 2)
    S->>E: callback version 1
    E-->>S: ignore obsolete callback
    S->>E: callback version 2
    E->>E: make B eligible
```

## State synchronization

```java
private final ReentrantLock lock = new ReentrantLock();
private State state = State.DISABLED;
private Thread runningThread;
private Runnable nextTask;
private ScheduledFuture<?> scheduledTask;
private long scheduleVersion;
```

The lock guards all mutable state. `SequentialTaskScheduler` implements `Lockable` and inherits its `locked()` methods for protected state transitions. A non-null runningThread identifies the execution owner and is also used to request interruption. A non-null scheduledTask indicates that the next task's scheduler callback has not yet been processed. The scheduleVersion distinguishes obsolete callbacks from the current submission.

User task bodies and cancellation retries run outside the lock. The lock is non-fair; admission order is not guaranteed. A task already claimed for execution may enter its body after disable or close.

## Cancellation and interruption

Disable and close discard waiting work, detach the scheduled future atomically and cancel that future outside the lock. Cancellation uses the configured Retry policy and stops when the future is done or cancellation succeeds. Obsolete callbacks cannot admit replacement work.

Running tasks are never interrupted by replacement submissions. Disable and close request interruption only when interruptOnCancel is enabled. Interruption is cooperative and does not release execution ownership. The executor does not clear the thread's interrupted status.

## Scheduler ownership and shutdown

Closing an executor shuts down a managed scheduler; an unmanaged scheduler is never shut down by this component. Successful cancellation uses shutdown(); failed cancellation during close uses shutdownNow() to prevent delayed callbacks from keeping the scheduler alive. Forced shutdown may interrupt scheduler workers regardless of interruptOnCancel.

Shutdown does not wait for termination by default. An optional timeout applies to forced shutdown, except when the running task closes its own scheduler. Cancellation failures from earlier replacements or disables are not retained; the forced shutdown decision is based on the future detached during close.

## Verification

Tests cover the standard `Executor` contract, lifecycle, sequential ownership, immediate and delayed replacement, obsolete callbacks, exceptions, interruption, cancellation retries, managed and unmanaged scheduler shutdown, and self-close.

`ReschedulingTask.enable()` schedules the initial refresh with zero delay and returns without waiting for it. Re-enabling during a running refresh does not overlap executions; its normal next refresh can supersede the waiting initial submission.
