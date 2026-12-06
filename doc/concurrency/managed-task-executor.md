# ManagedTaskExecutor

## Purpose

Manage task lifecycle and execution ownership independently of task-specific scheduling policy. ReschedulingTask will eventually delegate execution management to this component.

## Execution policies

| Policy | Running tasks | Pending policy |
| --- | --- | --- |
| SEQUENTIAL (default) | At most one | Replace the previous pending task |
| CONCURRENT | Unrestricted by policy | Independent submissions |

An idle executor executes on the calling thread. A busy sequential executor accepts the submission into a single pending slot, replacing any previous pending task. Concurrent execution admits each task independently. Disabled or closed executors reject submissions. A true return from execute means accepted, not necessarily completed or guaranteed to run; pending tasks may subsequently be replaced or discarded.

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
private Runnable pendingTask;
```

All reads and writes of these fields acquire the same lock. Checking lifecycle and execution policy and incrementing the running count therefore form one atomic admission operation. Completion transfers ownership to a pending task or decrements the count in finally, regardless of lifecycle or task failure.

The lock is released before invoking user code. Consequently, lifecycle operations and concurrent task admission do not wait for a running task to finish. State transitions require no replacement status objects or explicit compare-and-set retry loops. The pending task reference is guarded by the same lock, allowing replacement and ownership transfer to be coordinated atomically.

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
    E-->>B: true (pending)
    A->>E: finish: claim B, running remains 1
    A->>A: run B outside lock
    A->>E: finish: running = 0
```

## Pending replacement

```mermaid
sequenceDiagram
    participant A as Running task thread
    participant E as ManagedTaskExecutor
    participant B as Submitting thread
    A->>E: execute A: claim ownership
    B->>E: execute B: retain pending B
    B->>E: execute C: replace B with C
    A->>E: finish A: take C, retain ownership
    A->>A: run C outside lock
    A->>E: finish C: release ownership
```

The handover is atomic: the running count stays at one while taking a pending task, so another caller cannot claim ownership in between. Pending tasks run on the original executing thread using an iterative loop rather than recursion. Disable and close clear the pending slot but never release admitted execution ownership. A task already claimed for execution may enter its body after disable or close.

If a task throws, the executing thread drains remaining pending work before propagating the first failure, attaching later distinct failures as suppressed exceptions. The caller that submitted a pending task has already returned and does not receive its failure directly. Continuous pending submissions can extend the original execute call. This is the intermediate synchronous contract; delayed scheduling and a dedicated asynchronous failure policy remain future work.

## Next steps

1. Introduce delayed execution and independent concurrent submissions.
2. Manage scheduler resources, cancellation and configurable interruption.
3. Migrate ReschedulingTask after the independent contract is verified.

Replacement will never implicitly cancel a running task. For delayed tasks, the requested delay is measured from submission; if it expires while the sequential executor is busy, the pending task is eligible after the running task finishes.

## Verification

Tests cover lifecycle, synchronous caller-thread execution, sequential ownership across disable/enable, concurrent admission, exceptions, closing during execution, pending replacement, ownership handover, discarding pending work and continuation after failure. Tests have not been run in the current environment.
