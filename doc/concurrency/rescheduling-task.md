# ReschedulingTask — normal rescheduling

## Problem

The scheduler's future is not necessarily done while its callback is executing its final block. The refresh itself has finished, but scheduleNext runs before the callback returns. Replacing the tracked future can therefore cancel the callback that is currently finishing, potentially interrupting its own thread.

## Change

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

## Scope

This is a targeted fix, not a lifecycle redesign. The original State enum, atomic references, method signatures, and cancellation policy remain unchanged. The existing races involving concurrent disable/enable and future publication are not resolved by this change. In particular, overlapping refreshes across disable/enable cycles remain possible and should be addressed separately.

The test suite starts from the latest develop version, including the logger-based execution short-circuit tests. One regression test verifies that normal continuation does not cancel the predecessor and that disabling still cancels the successor.

Maven tests have not been executed in this environment.
