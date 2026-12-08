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

The task uses a single `AtomicLong` to represent lifecycle, refresh ownership and activation generation. No separate running flag is needed.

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
| execute | ENABLED → ENABLED_RUNNING | Run the refresh only if the callback generation also matches. |
| execute | Any other state or mismatched generation → unchanged | Skip the refresh. |
| disable | ENABLED → DISABLED | Advance the generation and cancel the tracked future. |
| disable | ENABLED_RUNNING → DISABLED_RUNNING | Advance the generation and cancel the tracked future without releasing refresh ownership. |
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

### Activation generation

A scheduled callback can survive a failed cancellation. If the task is subsequently enabled again, checking only whether the lifecycle state is ENABLED would allow that obsolete callback to execute in the new activation.

An activation generation is a lifecycle version number shared by the callbacks scheduled during an uninterrupted enabled period. Each successful disable advances the generation, invalidating callbacks from the previous activation. Enabling preserves the new generation, as do ordinary refresh executions and completion. Repeated enable or disable calls that do not change the lifecycle do not advance it. Closing is terminal, so no callback can acquire execution ownership regardless of its generation.

The generation identifies an activation, not an individual refresh, future or thread.

```mermaid
sequenceDiagram
    participant C as Lifecycle caller
    participant S as Atomic state
    participant A as Old callback
    participant B as New callback
    C->>S: enable (generation 0)
    Note over A: Captures generation 0
    C->>S: disable (generation 1)
    Note over A: Cancellation fails
    C->>S: enable (generation 1)
    Note over B: Captures generation 1
    A->>S: claim ENABLED, generation 0
    S-->>A: rejected (generation mismatch)
    B->>S: claim ENABLED, generation 1
    S-->>B: ENABLED_RUNNING, generation 1
```

#### Atomic state and generation encoding

The lifecycle state and generation must be checked together when acquiring execution ownership. Two separate atomic variables are insufficient: another thread could disable and re-enable the task after the generation check but before the lifecycle transition.

Both values are therefore encoded in the same 64-bit `long`, stored in an `AtomicLong`:

```text
Bits:  63 .................................. 3 | 2 ... 0
       Activation generation (61 bits)         | State (3 bits)
```

Three bits are sufficient for the five lifecycle states. The remaining 61 bits represent the generation.

```java
long encoded = (generation << STATE_BITS) | ordinal();
```

The state is decoded using the low-bit mask and a cached array of enum constants; the generation is decoded using an unsigned right shift.

Each scheduled callback captures its generation. To acquire execution ownership, it performs a single atomic comparison and exchange:

```java
long expected = State.ENABLED.encode(generation);
long previous = state.compareAndExchange(
        expected, State.ENABLED_RUNNING.encode(generation));
```

The callback executes only when the returned value equals the expected encoded value. This atomically validates the generation and the lifecycle state while transitioning to ENABLED_RUNNING.

Packing both values into one primitive allows the operation to remain atomic without explicit locks or allocating a composite state object on each transition. A successful disable also changes both lifecycle state and generation in one atomic update.

A refresh that has already acquired ownership is allowed to finish even if the generation advances while it is running. If the task is re-enabled during that refresh, completion preserves the current generation and normal rescheduling can continue with it.

The tracked scheduled future remains a separate atomic reference; packing the lifecycle and generation does not make future publication or cancellation atomic with lifecycle transitions.

#### Generation capacity and wraparound

With three bits reserved for the lifecycle state, an `AtomicLong` provides 61 generation bits. An `AtomicInteger` would provide 29 generation bits with the same encoding scheme.

| Property | AtomicInteger (reference) | AtomicLong (current implementation) |
| --- | ---: | ---: |
| Total bits | 32 | 64 |
| Lifecycle state bits | 3 | 3 |
| Generation bits | 29 | 61 |
| Maximum generation | 536,870,911 | 2,305,843,009,213,693,951 |
| Increments until wraparound | 536,870,912 | 2,305,843,009,213,693,952 |

Starting at generation zero, the approximate time until the generation wraps around is:

| Successful disables per second | AtomicInteger | AtomicLong |
| ---: | ---: | ---: |
| 1 | 17 years | 73 billion years |
| 100 | 62 days | 731 million years |
| 1,000 | 6.2 days | 73 million years |
| 1,000,000 | 8.9 minutes | 73,000 years |

These estimates assume a sustained rate of successful disable operations and 365.25 days per year. The generation advances only when an enabled task is successfully disabled, not on every refresh or scheduling operation. Each increment therefore requires a preceding activation.

Wraparound is not itself a failure: it creates a potential identity collision only if a stale callback survives an entire generation cycle and attempts to execute when its generation is current again.

An `AtomicInteger` could be sufficient for many practical workloads, but `AtomicLong` makes generation reuse practically impossible without requiring an additional atomic variable or explicit lock. Atomic operations on 64-bit values generally have comparable costs on modern 64-bit processors, although actual performance is platform-dependent. The wider representation is chosen primarily as a safety margin.

#### Regression test

`shouldIgnoreObsoleteCallbackAfterReenableWhenCancellationFails` simulates failed cancellation, re-enables the task, then invokes the obsolete callback. The callback must not execute a third refresh, schedule another future or disturb the current activation.

### Guarantees and remaining limitations

The atomic transition into ENABLED_RUNNING prevents two refresh bodies from owning execution simultaneously and rejects callbacks from obsolete activation generations. Disabling does not release that ownership, and re-enabling a running task cannot start another refresh through enable.

The transition back to ENABLED and the subsequent scheduleNext call are separate operations. A disable/enable cycle in that interval can still cause competing scheduling attempts. The activation generation does not identify individual scheduling operations within the same activation. Conditional future publication and cancellation address specific races, but the future reference remains separate from the encoded lifecycle state. In particular, a reference changing and returning to its original value (the ABA problem) is not detected by reference comparison alone. Consequently this is not yet a guarantee of exactly one scheduling chain under every interleaving.

### Regression test

`shouldNotStartAnotherExecutionWhenReenabledWhileRunning` blocks the initial refresh, disables and re-enables the task, verifies that no second refresh or premature scheduling occurs, then releases the initial refresh and verifies one successor with the configured delay.

All existing tests are retained. The new test has not been executed in this environment.
