# ReschedulingTask — concurrency design

## Normal rescheduling

### Problem

The scheduler's future is not necessarily done while its callback is executing its final block. The refresh itself has finished, but scheduleNext runs before the callback returns. Replacing the tracked future can therefore cancel the callback that is currently finishing, potentially interrupting its own thread.

### Change

Capture the tracked future before invoking the refresh. In the finally block, detach that exact future with compareAndSet before calling scheduleNext. Do not require the future to report isDone: the refresh has already finished.

```mermaid
sequenceDiagram
    participant E as Current callback
    participant T as Tracked future
    participant S as Scheduler
    E->>T: capture predecessor
    E->>E: run refresh
    E->>T: compareAndSet(predecessor, null)
    E->>S: schedule successor
    S-->>E: new future
    E->>T: publish successor
    E->>E: return normally
```

The existing replacement and orphan cancellation logic in scheduleNext remains unchanged. The compareAndSet prevents blindly clearing a different future published after the captured reference was read.

### Scope of the predecessor cancellation fix

This is a targeted fix, not a lifecycle redesign. The original State enum, atomic references, method signatures, and cancellation policy remain unchanged. The existing races involving concurrent disable/enable and future publication are not resolved by this change. The running-state extension below addresses overlapping refresh bodies, but not every scheduling ownership race.

The test suite starts from the latest develop version, including the logger-based execution short-circuit tests. One regression test verifies that normal continuation does not cancel the predecessor and that disabling still cancels the successor.

Maven tests have not been executed in this environment.

## Lifecycle and execution states

The task uses the existing atomic state reference to represent both lifecycle and refresh ownership. No separate running flag is needed.

| State | Enabled | Refresh ownership | Meaning |
| --- | --- | --- | --- |
| DISABLED | No | No | An enable may start an immediate refresh. |
| ENABLED | Yes | No | A refresh may acquire ownership. A scheduler future may or may not exist. |
| ENABLED_RUNNING | Yes | Yes | A refresh owns execution and may schedule its successor upon completion. |
| DISABLED_RUNNING | No | Yes | A refresh still owns execution, but continuation is disabled. |
| CLOSED | No | Not represented | Terminal state; an already admitted refresh may still finish. |

Ownership starts at the successful compareAndExchange in execute, before invoking the refresh. It ends in the finally block after the refresh finishes, not when the scheduler future reports completion.

### State transitions

```mermaid
stateDiagram-v2
    [*] --> DISABLED
    DISABLED --> ENABLED: enable
    ENABLED --> ENABLED_RUNNING: execute claims ownership
    ENABLED_RUNNING --> ENABLED: refresh finishes
    ENABLED --> DISABLED: disable
    ENABLED_RUNNING --> DISABLED_RUNNING: disable
    DISABLED_RUNNING --> ENABLED_RUNNING: enable
    DISABLED_RUNNING --> DISABLED: refresh finishes
    DISABLED --> CLOSED: close
    ENABLED --> CLOSED: close
    ENABLED_RUNNING --> CLOSED: close
    DISABLED_RUNNING --> CLOSED: close
```

| Operation | Transition | Action |
| --- | --- | --- |
| enable | DISABLED → ENABLED | Attempt immediate execution on the caller's thread. |
| enable | DISABLED_RUNNING → ENABLED_RUNNING | Return true without invoking execute again. |
| enable | ENABLED or ENABLED_RUNNING → unchanged | Return false. |
| enable | CLOSED → CLOSED | Throw IllegalStateException. |
| execute | ENABLED → ENABLED_RUNNING | Run the refresh. |
| execute | Any other state → unchanged | Skip the refresh. |
| disable | ENABLED → DISABLED | Cancel the tracked future. |
| disable | ENABLED_RUNNING → DISABLED_RUNNING | Cancel the tracked future without releasing refresh ownership. |
| disable | Any other state → unchanged | Return false. |
| Refresh completion | ENABLED_RUNNING → ENABLED | Detach the captured future and attempt normal rescheduling. |
| Refresh completion | DISABLED_RUNNING → DISABLED | Detach the captured future and skip rescheduling. |
| Refresh completion | CLOSED → CLOSED | Skip rescheduling. |
| close | Any state → CLOSED | Cancel the tracked future and close the scheduler if managed. |

### Disable and re-enable during a refresh

```mermaid
sequenceDiagram
    participant R as Refresh thread
    participant C as Lifecycle caller
    participant S as Atomic state
    R->>S: ENABLED → ENABLED_RUNNING
    R->>R: run refresh
    C->>S: disable: ENABLED_RUNNING → DISABLED_RUNNING
    C->>S: enable: DISABLED_RUNNING → ENABLED_RUNNING
    Note over C: No second execute call
    R->>R: finish refresh and detach predecessor
    R->>S: ENABLED_RUNNING → ENABLED
    R->>R: scheduleNext using normal delay
```

If the task remains disabled, the refresh instead transitions to DISABLED on completion and does not schedule another callback. The next enable may then start immediately.

The existing interruptOnCancel option remains unchanged. Its default is false; if explicitly enabled, cancelling a running scheduler future may interrupt the refresh. Cancellation does not itself release refresh ownership.

### Guarantees and remaining limitations

The atomic transition into ENABLED_RUNNING prevents two refresh bodies from owning execution simultaneously. Disabling does not release that ownership, and re-enabling a running task cannot start another refresh through enable.

The transition back to ENABLED and the subsequent scheduleNext call are separate operations. A disable/enable cycle in that interval can still cause competing scheduling attempts. Callback identity before future publication and cancellation ownership across concurrent lifecycle operations are also outside this change. Consequently this is not yet a guarantee of exactly one scheduling chain under every interleaving.

### Regression test

`shouldNotStartAnotherExecutionWhenReenabledWhileRunning` blocks the initial refresh, disables and re-enables the task, verifies that no second refresh or premature scheduling occurs, then releases the initial refresh and verifies one successor with the configured delay.

All existing tests are retained. The new test has not been executed in this environment.
