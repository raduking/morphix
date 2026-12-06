# ManagedTaskExecutor

## Purpose

Manage task lifecycle and execution ownership independently of task-specific scheduling policy. ReschedulingTask will eventually delegate execution management to this component.

## Execution policies

| Policy | Running tasks | Planned pending policy |
| --- | --- | --- |
| SEQUENTIAL (default) | At most one | Replace the previous pending task |
| CONCURRENT | Unrestricted by policy | Independent submissions |

The first implementation supports synchronous execution only. A busy sequential executor currently returns false from execute; this is an intermediate contract until pending replacement is implemented. No pending task is silently accepted.

## Lifecycle

```mermaid
stateDiagram-v2
    [*] --> DISABLED
    DISABLED --> ENABLED: enable
    ENABLED --> DISABLED: disable
    DISABLED --> CLOSED: close
    ENABLED --> CLOSED: close
```

### State synchronization

Lifecycle and execution ownership are represented by mutable fields guarded by a single ReentrantLock:

```java
private final ReentrantLock lock = new ReentrantLock();
private State state = State.DISABLED;
private int running;
```

All reads and writes of these fields acquire the same lock. Checking lifecycle and execution policy and incrementing the running count therefore form one atomic admission operation. Completion decrements the count in finally, regardless of lifecycle or task failure.

The lock is released before invoking user code. Consequently, lifecycle operations and concurrent task admission do not wait for a running task to finish. State transitions require no replacement status objects or explicit compare-and-set retry loops. A future pending task reference can be guarded by the same lock, allowing pending replacement and ownership transfer to be coordinated atomically.

The lock is non-fair (the standard ReentrantLock default); no admission ordering guarantee is provided.

Disabling or closing does not release the ownership of a running task. Closing is terminal; enabling a closed executor throws IllegalStateException. No threads or scheduler resources are owned yet. A task admitted just before disable or close can still enter its body afterward.

```mermaid
sequenceDiagram
    participant A as Task A
    participant E as ManagedTaskExecutor
    participant B as Lifecycle caller
    A->>E: execute: running = 1
    B->>E: disable
    B->>E: enable
    B->>E: execute B (sequential)
    E-->>B: false (busy)
    A->>E: finish: running = 0
```

## Next steps

1. Introduce pending replacement for sequential execution.
2. Introduce delayed execution and independent concurrent submissions.
3. Manage scheduler resources, cancellation and configurable interruption.
4. Migrate ReschedulingTask after the independent contract is verified.

Replacement will never implicitly cancel a running task. For delayed tasks, the requested delay is measured from submission; if it expires while the sequential executor is busy, the pending task is eligible after the running task finishes.

## Verification

Tests cover lifecycle, synchronous caller-thread execution, sequential ownership across disable/enable, concurrent admission, exceptions and closing during execution. Tests have not been run in the current environment.
