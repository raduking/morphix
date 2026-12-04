# ReschedulingTask — concurrency design

## Contract

- Enabling an idle task runs its refresh immediately on the calling thread.
- Disabling prevents continuation and detaches pending work. A running refresh retains exclusive ownership until it finishes.
- Enabling while a refresh is running permits that refresh to schedule its successor after the usual delay; it does not start another refresh.
- Closing permanently prevents further enabling.
- Cancellation is cleanup, not the mechanism that releases running ownership. The existing explicit interruptOnCancel option is retained; interruption is cooperative.

## State model

```mermaid
classDiagram
    ReschedulingTask --> Status : atomic reference
    Status --> State : immutable lifecycle
    Status --> Phase : immutable execution phase
    Status --> Execution : optional identity
    Execution --> ScheduledFuture : atomic reference
    class State {
        DISABLED
        ENABLED
        CLOSED
    }
    class Phase {
        IDLE
        PENDING
        RUNNING
    }
    class Execution {
        AtomicReference future
        volatile boolean cancellationRequested
    }
```

Status is the authoritative immutable snapshot. The execution identity identifies one invocation, not an enabled period. There is no activation object. Idle has no execution. Pending and running have exactly one execution. Pending is only valid while enabled; running can coexist with any lifecycle state.

| Operation | Transition |
| --- | --- |
| enable while idle | DISABLED/IDLE → ENABLED/RUNNING |
| enable while running | DISABLED/RUNNING → ENABLED/RUNNING (same execution) |
| disable while pending | ENABLED/PENDING → DISABLED/IDLE |
| disable while running | ENABLED/RUNNING → DISABLED/RUNNING (same execution) |
| callback admission | ENABLED/PENDING → ENABLED/RUNNING (same execution) |
| completion while enabled | ENABLED/RUNNING → ENABLED/PENDING (new execution) |
| completion while disabled | DISABLED/RUNNING → DISABLED/IDLE |
| close | CLOSED with running ownership retained until completion, otherwise IDLE |

Every transition uses compareAndSet on the entire snapshot. Losing a race means rereading the status and deciding again. No user refresh, delay supplier, scheduler submission, or cancellation retry runs within a monitor.

## Normal continuation

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Running: enable
    Running --> Pending: finish and reserve successor
    Pending --> Running: callback claims ownership
    Pending --> Idle: disable and detach
    Running --> Idle: finish while disabled or closed
```

The delay is calculated while retaining running ownership. Only after user work finishes may a successor be reserved. The previous future is not cancelled as part of normal continuation.

## Disable and enable during a refresh

```mermaid
sequenceDiagram
    participant R as Refresh thread
    participant C as Lifecycle caller
    participant S as Atomic status
    R->>S: ENABLED/RUNNING E1
    C->>S: disable: DISABLED/RUNNING E1
    C->>S: enable: ENABLED/RUNNING E1
    Note over C: No second refresh starts
    R->>R: finish refresh and calculate delay
    R->>S: ENABLED/PENDING E2
    Note over S: E2 runs after the supplied delay
```

Running ownership survives disabling. The new enable does not acquire a second execution. If completion wins the race and releases ownership first, enabling instead starts an immediate refresh.

## Pending cancellation and late publication

```mermaid
sequenceDiagram
    participant P as Submitting thread
    participant S as Atomic status
    participant C as Lifecycle caller
    P->>S: reserve PENDING E1
    P->>P: submit callback E1
    C->>S: disable: detach E1
    C->>P: request cancellation of E1
    C->>S: enable: RUNNING E2
    P->>P: publish F1 into E1
    P->>P: observe cancellation and cancel F1
```

The callback must claim the exact pending execution before invoking refresh. A detached callback cannot claim a different execution even if cancellation fails. Publishing a future after cancellation cannot overwrite another execution's handle. The cancellation requester and submitting thread use getAndSet(null) to compete for cleanup of the same handle.

A callback can also run and reserve its successor before schedule returns. Each execution has its own future field so late publication remains isolated.

## Invariants and limitations

1. Only a successful transition into RUNNING admits a refresh.
2. Running ownership is retained across lifecycle changes and is released only after refresh completion or failure.
3. A pending callback can only claim its own identity.
4. A normal continuation does not cancel its predecessor.
5. Closing is terminal.

Admission is the atomic transition into RUNNING, not the first instruction of user code. A thread already admitted may be suspended before invoking the refresh. Disabling does not revoke this admission.

The public interruptOnCancel option is preserved for compatibility; the default is false. Cancelling a running future does not release its execution ownership. An immediate synchronous refresh has no scheduler future to interrupt.

isScheduled reports an unfinished published future for the enabled task, not a reservation or synchronous refresh. It is an observational snapshot.

Scheduling rejection releases the reservation and is propagated unless cancellation was requested. Recovery from scheduling failure, self-close on a managed executor thread, and bounded termination of an in-flight submission remain outside the scope of this refactoring. The existing managed executor shutdown policy is retained.

## Verification

The test suite was rebuilt from develop. Tests that previously invoked private scheduling methods now exercise public operations and captured callbacks. Expectations of predecessor cancellation were intentionally changed to normal completion. New regression tests cover resuming a running execution, obsolete callbacks after re-enabling, and early callback execution before publication.

This document describes the intended contract and static reasoning; it does not establish that the Maven test suite has passed.
