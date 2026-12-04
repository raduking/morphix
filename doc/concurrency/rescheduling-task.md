# ReschedulingTask — concurrency design

This document describes the activation and execution ownership model, the races it addresses, and its remaining limitations. It is a design review, not a proof that every interleaving is correct.

## 1. The model

A task is a reusable configuration. An activation is one enabled period of that task. An execution is one invocation in that period. A scheduled future is the executor's handle for a submitted invocation, not its logical identity.

```mermaid
classDiagram
    ReschedulingTask --> Activation : atomic reference
    Activation --> State : immutable state
    Activation --> Execution : atomic reference
    Execution --> ScheduledFuture : atomic reference
    ReschedulingTask --> ScheduledExecutorService : scheduler
    ScheduledExecutorService ..> Execution : callback captures identity
    class State {
        DISABLED
        ENABLED
        CLOSED
    }
    class Activation {
        final State state
        AtomicReference execution
    }
    class Execution {
        AtomicReference future
    }
```

| Reference | Meaning | Writers |
| --- | --- | --- |
| `ReschedulingTask.activation` | Which activation is currently authoritative | enable, disable, close |
| `Activation.state` | Immutable classification of that activation | constructor only |
| `Activation.execution` | Current logical execution or submission reservation | enable, scheduleNext, cancellation |
| `Execution.future` | Executor handle, once returned by schedule | submitting thread, cancellation |

The disabled and closed objects are shared sentinels. An enabled activation is always a new object. Its state remains ENABLED even after it becomes obsolete. Therefore checking its state alone is insufficient: `isActive` also compares object identity with the task's current activation.

## 2. State transitions

```mermaid
stateDiagram-v2
    [*] --> Disabled
    Disabled --> Enabled: enable / new activation
    Enabled --> Disabled: disable / detach activation
    Enabled --> Closed: close / detach activation
    Disabled --> Closed: close
    Closed --> Closed: repeated close
```

The atomic reference operations are the lifecycle transition points:

- enable: compareAndExchange(DISABLED, next).
- disable: compareAndSet(current, DISABLED).
- close: getAndSet(CLOSED).

Cancellation is subsequent cleanup, not the transition itself. A new activation may start while cancellation of an earlier one is still in progress.

## 3. Normal execution

```mermaid
sequenceDiagram
    participant C as Caller
    participant T as ReschedulingTask
    participant A as Activation A
    participant S as Scheduler
    C->>T: enable()
    T->>A: publish initial execution E0
    T->>T: publish A atomically
    T->>T: execute(A, E0) synchronously
    T->>T: run refresh and compute next delay
    T->>A: compareAndSet(E0, E1)
    T->>S: schedule callback(A, E1)
    S-->>T: future F1
    T->>A: E1.future = F1
    T-->>C: true
    S->>T: execute(A, E1)
    T->>T: run refresh and compute next delay
    T->>A: compareAndSet(E1, E2)
    T->>S: schedule callback(A, E2)
    S-->>T: future F2
    T->>A: E2.future = F2
```

The initial execution has no scheduled future because it runs on the enabling thread. Each subsequent execution reserves a new identity before submission. The predecessor is not cancelled during normal continuation: its refresh has finished and its callback is returning.

## 4. Why activation identity matters

The previous implementation used a shared state and a shared future. An old callback could see ENABLED after a disable/enable cycle and mistake the new activation for its own.

```mermaid
sequenceDiagram
    participant A as Old execution A
    participant T as Task
    participant B as New execution B
    A->>A: refresh running
    T->>T: disable / detach A
    T->>T: enable / publish B
    T->>B: initial refresh
    B->>T: schedule successor for B
    A->>T: scheduleNext(A, old execution)
    T-->>A: isInactive(A) = true; return
```

The old activation cannot mutate B's execution reference. Even if cancellation fails, a callback that observes its activation is obsolete returns without running or rescheduling.

## 5. Why execution identity matters

A scheduler can invoke a callback before the submitting thread publishes the returned future. A positive delay does not prove publication happens first: the submitting thread may be suspended.

```mermaid
sequenceDiagram
    participant P as Submitting thread
    participant A as Activation
    participant S as Scheduler callback
    P->>A: reserve E1
    P->>S: submit E1
    Note over P: suspended before publishing F1
    S->>A: verify E1 is current
    S->>S: refresh
    S->>A: reserve E2
    S->>A: publish F2 into E2
    P->>A: publish F1 into E1
    Note over A: current execution remains E2
```

A late F1 publication cannot overwrite F2 because the futures are stored in distinct objects. No waiting or monitor is required.

## 6. Disable during submission

```mermaid
sequenceDiagram
    participant P as Submitting thread
    participant T as Task
    participant D as Disabling thread
    P->>T: reserve E1 in A
    P->>P: schedule E1
    D->>T: replace A with DISABLED
    D->>T: detach E1 from A
    Note over D: E1.future may still be null
    P->>P: publish F1 into E1
    P->>T: isInactive(A)
    P->>P: detach and cancel F1
```

If cancellation sees the published future first, it removes it with getAndSet(null). If cancellation sees no future, the submitting thread performs cleanup after publication. The two paths compete for the same future reference; neither touches another activation.

## 7. Reading scheduleNext

| Step | Purpose |
| --- | --- |
| Check activation | Avoid unnecessary delay calculation for obsolete activations |
| Calculate delay | User-supplied code may take time or trigger lifecycle changes |
| Check activation and compareAndSet(previous, next) | Reserve a successor only for the expected predecessor |
| Check activation again | Remove reservation if invalidated during reservation |
| Submit callback | External operation; not atomic with lifecycle changes |
| Publish future into next | Attach handle to its own execution, never to a successor |
| Check activation again | Cancel a late handle if activation was invalidated |

The repeated checks are not interchangeable. They surround operations during which another thread can change ownership. They do not form one atomic transaction.

## 8. Invariants and limits

Under an executor that invokes each submitted callback once, and a synchronous execution wrapper:

- The task has at most one authoritative enabled activation.
- Each activation has at most one authoritative execution reference.
- An obsolete activation cannot replace or cancel a newer activation's future.
- A normal continuation does not cancel its predecessor.
- A late future publication cannot replace a successor's future.
- Closing prevents all later successful enable operations.

These are ownership invariants, not guarantees that only one physical callback or future exists at any instant. Old callbacks may still be running, cancellation may fail, and the executor may retain cancelled entries.

### Remaining review findings

1. **Admission is not execution.** execute checks activation and execution identity, then invokes user code. A thread can be suspended after those checks, another thread can disable or close the task, and the first thread can subsequently start the refresh. The implementation therefore does not guarantee that no refresh starts after disable returns. The same applies to close. Strict admission coordination would require a separately defined contract and mechanism.
2. **Cross-activation overlap.** An old refresh can overlap the synchronous initial refresh of a new activation. This remains possible even with interruption enabled because interruption is cooperative and the initial refresh has no future.
3. **Cancellation during future publication.** A scheduled callback can already be running while its future has not been published. disable may return before interruption or cancellation is attempted. If a submission never returns, cleanup cannot complete.
4. **Managed close and in-flight submission.** close can see a reservation without a future and choose graceful executor shutdown. If a delayed future is already accepted but publication is stalled, executor.close may wait for that task. The termination timeout only applies to the shutdownNow path. Closing from the scheduler's own callback also warrants a dedicated test because waiting for its own termination can deadlock.
5. **Scheduling failure.** RejectedExecutionException clears the reservation and is propagated if the activation is still active; the task may remain enabled with no future. Other failures (delay supplier, scheduler unwrap, logging) have no equivalent recovery. A defined failure policy is needed before claiming continued scheduling.
6. **Observability.** isScheduled is a snapshot of an unfinished published future, not of logical execution or reservation. It can be false while a refresh or submission is in progress. Multiple reads are not a transactional snapshot.
7. **Cleanup versus correctness.** cancel returning true does not prove user code stopped; returning false does not imply the old activation can reschedule. Cancellation retries and resource shutdown are independent of identity-based ownership.

## 9. Regression coverage audit

Compared with develop, eight test methods were removed and three added. Tests that invoke private methods by reflection should be adapted to drive real callbacks or public lifecycle operations, not simply dropped. Exact messages may change, but meaningful observability and behaviour should remain covered.

| Removed test | Required disposition |
| --- | --- |
| shouldSkipExecutionWhenDisabled | Replace with invocation of captured callback while disabled; also test after re-enable |
| shouldNotCancelTaskIfEnabledBackAfterDisabled | Restore as late publication race: old submission returns after new activation publishes; old future cancelled, new future untouched |
| shouldLogWhenReplacingPreviouslyScheduledTaskWithNewOne | Replace with normal continuation diagnostics and no predecessor cancellation |
| shouldLogWhenNewTaskWasAlreadyScheduledCancellingNotNeeded | Replace with late publication and cancellation ownership diagnostics |
| shouldLogWhenSkippingExecutionBecauseTaskIsDisabled | Restore via captured stale callback and logger verification |
| shouldLogWhenSkippingSchedulingBecauseTaskIsDisabled | Restore via blocked refresh or delay supplier; verify no submission and decide expected diagnostic |
| shouldCancelPreviouslyPublishedFutureWhenReschedulingWhileAnotherIsPending | Previous forced private scheduling is no longer a supported operation; replace with normal callback continuation test |
| shouldNotCancelScheduledTaskWhenReplacingWithTheSameFutureReference | Previous forced private scheduling is no longer supported; explicitly document executor handle assumptions or retain a callback-based test if supported |

New tests already present: shouldNotReschedulePreviousLifecycle, shouldRetainSuccessorWhenCallbackRunsBeforeFuturePublication, shouldIgnoreCallbackFromDisabledLifecycle. They cover important cases but are not a complete replacement for the removed coverage.

Additional deterministic tests should use captured callbacks, controlled mock scheduler returns, latches with timeouts, and worker futures to surface exceptions. Cover disable before/after reservation, disable before/after future publication, re-enable during cancellation, late return after successor publication, cancellation failure, rejection, and close during submission. Avoid relying on sleep for ordering.

## 10. Review decision

Do not merge solely because the model can be drawn or because the number of lines decreased. Define the lifecycle contract, restore behavioural coverage, and execute the full test suite. Consider simplifying the representation only after establishing these invariants and test cases; removing a reference without accounting for early callback publication or lifecycle ownership would reintroduce the races.

This document reflects static inspection of the current branch; no test execution or formal verification is implied.
