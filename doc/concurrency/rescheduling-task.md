# ReschedulingTask — concurrency design

## Contract

A single refresh chain is controlled by enable and disable. Enabling an idle task runs immediately on the calling thread. Disabling prevents continuation and cancels pending work. A running refresh retains ownership until completion; enabling it again permits normal continuation rather than starting another refresh. Closing is terminal.

## State

```mermaid
classDiagram
    ReschedulingTask --> Status : AtomicReference
    Status --> State
    Status --> CompletableFuture : optional scheduledTask
    CompletableFuture --> ScheduledFuture : published handle
    class Status {
        State state
        boolean running
        CompletableFuture scheduledTask
    }
    class State {
        DISABLED
        ENABLED
        CLOSED
    }
```

The immutable Status combines lifecycle, running ownership and the scheduled task reservation in one atomic reference. The running flag is not an independent atomic variable: releasing it and reserving the next callback must be one operation.

The CompletableFuture is a reservation for a scheduler handle that may not have been returned yet. It is also the identity of the callback. It is not the refresh computation itself.

| Event | Atomic change |
| --- | --- |
| Enable while idle | ENABLED, running=true |
| Disable while running | DISABLED, running=true, detach handle |
| Enable while running | ENABLED, running=true, no new refresh |
| Complete while enabled | running=false, reserve successor |
| Scheduled callback claims its reservation | running=true |
| Disable while pending | DISABLED, detach reservation |
| Complete while disabled or closed | running=false, no reservation |

## Disable and re-enable while running

```mermaid
sequenceDiagram
    participant R as Refresh
    participant C as Lifecycle caller
    participant S as Atomic status
    R->>S: ENABLED, running
    C->>S: disable: DISABLED, running
    C->>S: enable: ENABLED, running
    Note over C: No second refresh
    R->>R: finish and calculate delay
    R->>S: release running and reserve successor
```

The completion transition is atomic with reservation. If completion releases ownership while disabled first, a subsequent enable starts immediately.

## Cancellation and publication

```mermaid
sequenceDiagram
    participant S as Submitting thread
    participant C as Lifecycle caller
    S->>S: publish reservation
    S->>S: submit callback
    C->>C: disable and detach reservation
    C->>S: register cancellation on reservation
    S->>S: scheduler returns handle
    S->>S: complete reservation
    S->>S: cancel detached handle
```

Cancellation only touches the detached reservation. A callback must atomically claim its own reservation before running; cancellation failure cannot give an obsolete callback ownership. A late scheduler return cannot replace a successor because each reservation is distinct. Normal continuation never cancels its predecessor.

## Limits

The existing interruptOnCancel option remains available, defaulting to false. Interruption is cooperative and does not release running ownership. A synchronous initial refresh has no scheduler handle to interrupt. Admission into running state is distinct from the first instruction of user code. The execution wrapper is assumed synchronous.

isScheduled observes an unfinished published scheduler handle, not the running flag or an unpublished reservation. Managed scheduler shutdown and scheduling failure recovery retain their existing limitations; late cancellation failure cannot be reported synchronously to a caller that has already returned. No claim is made that executor internals are lock-free.

## Tests

Start from the latest develop tests, including logger-based execution short-circuit tests. Adapt private scheduling tests to exercise captured callbacks and verify normal predecessor completion. Additional regression coverage checks re-enabling a running task, stale callbacks and early callback execution before handle publication. Maven execution is required before merge; this document reflects static review.
