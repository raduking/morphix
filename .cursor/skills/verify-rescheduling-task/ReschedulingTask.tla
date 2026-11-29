---------------------------- MODULE ReschedulingTask ----------------------------
(***************************************************************************)
(* Model of the enable / disable / close / reschedule protocol of          *)
(* src/main/java/org/morphix/lang/thread/ReschedulingTask.java             *)
(*                                                                         *)
(* One step of this model is one atomic operation of the Java code: one    *)
(* AtomicReference state transition, one read of isEnabled() or            *)
(* isDisabled(), one ScheduledExecutorService.schedule(...) call, or one   *)
(* Future.cancel(...) call (with the isDone check in front of it). The     *)
(* label of each step names the Java method and statement it models.       *)
(*                                                                         *)
(* The scheduled futures are the ones the scheduler holds. A future that   *)
(* is "pending" will run execute() on a scheduler thread when it fires.    *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    Clients,      \* threads that call enable(), disable() and close()
    Workers,      \* scheduler threads that run execute() when a future fires
    MaxOps,       \* how many calls each client thread makes
    MaxFutures    \* how many scheduled futures the run may create

NONE == 0       \* no future (a null scheduledTask)

Threads == Clients \union Workers
FutureIds == 1..MaxFutures
LifecycleStates == {"disabled", "enabled", "closed"}

VARIABLES
    lifecycle,      \* ReschedulingTask.State (DISABLED / ENABLED / CLOSED)
    scheduledTask,  \* ReschedulingTask.scheduledTask (NONE = null)
    fut,            \* state of every future the scheduler created
    nextId,         \* id of the next future schedule(...) creates
    pc,             \* where each thread is in the Java code
    newTask,        \* scheduleNext(): local variable newTask of each thread
    victim,         \* cancelScheduledTask(): local variable taskToCancel of each thread
    opsLeft,        \* calls each client thread may still make
    last            \* thread and Java statement of the latest step (trace readability only)

vars == <<lifecycle, scheduledTask, fut, nextId, pc, newTask, victim, opsLeft, last>>

Pending == {f \in FutureIds : fut[f] = "pending"}

IsEnabled == lifecycle = "enabled"

\* No thread is inside enable(), disable(), close(), execute() or scheduleNext().
Quiescent == \A t \in Threads : pc[t] = "idle"

Init ==
    /\ lifecycle = "disabled"
    /\ scheduledTask = NONE
    /\ fut = [f \in FutureIds |-> "unused"]
    /\ nextId = 1
    /\ pc = [t \in Threads |-> "idle"]
    /\ newTask = [t \in Threads |-> NONE]
    /\ victim = [t \in Threads |-> NONE]
    /\ opsLeft = [c \in Clients |-> MaxOps]
    /\ last = [thread |-> "-", step |-> "initial state"]

\* Future.cancel: only a future that has not fired yet is stopped.
CancelFuture(f) ==
    fut' = IF f \in Pending THEN [fut EXCEPT ![f] = "cancelled"] ELSE fut

GoTo(t, label) == pc' = [pc EXCEPT ![t] = label]

Mark(t, what) == last' = [thread |-> t, step |-> what]

(***************************************************************************)
(* Client calls                                                            *)
(***************************************************************************)

CallEnable(c) ==
    /\ pc[c] = "idle" /\ opsLeft[c] > 0
    /\ Mark(c, "enable() is called")
    /\ GoTo(c, "enable.cas")
    /\ opsLeft' = [opsLeft EXCEPT ![c] = @ - 1]
    /\ UNCHANGED <<lifecycle, scheduledTask, fut, nextId, newTask, victim>>

CallDisable(c) ==
    /\ pc[c] = "idle" /\ opsLeft[c] > 0
    /\ Mark(c, "disable() is called")
    /\ GoTo(c, "disable.cas")
    /\ opsLeft' = [opsLeft EXCEPT ![c] = @ - 1]
    /\ UNCHANGED <<lifecycle, scheduledTask, fut, nextId, newTask, victim>>

CallClose(c) ==
    /\ pc[c] = "idle" /\ opsLeft[c] > 0
    /\ Mark(c, "close() is called")
    /\ GoTo(c, "close.set")
    /\ opsLeft' = [opsLeft EXCEPT ![c] = @ - 1]
    /\ UNCHANGED <<lifecycle, scheduledTask, fut, nextId, newTask, victim>>

(***************************************************************************)
(* enable(): state.compareAndExchange(DISABLED, ENABLED), then execute()   *)
(***************************************************************************)

EnableCas(c) ==
    /\ pc[c] = "enable.cas"
    /\ Mark(c, "enable(): state.compareAndExchange(DISABLED, ENABLED)")
    /\ IF lifecycle = "disabled"
          THEN /\ lifecycle' = "enabled"
               /\ GoTo(c, "execute.check")
          ELSE /\ lifecycle' = lifecycle
               /\ GoTo(c, "idle")
    /\ UNCHANGED <<scheduledTask, fut, nextId, newTask, victim, opsLeft>>

(***************************************************************************)
(* disable(): state.compareAndSet(ENABLED, DISABLED), cancelScheduledTask()*)
(* close():   state.set(CLOSED), then cancelScheduledTask()                *)
(***************************************************************************)

DisableCas(c) ==
    /\ pc[c] = "disable.cas"
    /\ Mark(c, "disable(): state.compareAndSet(ENABLED, DISABLED)")
    /\ IF lifecycle = "enabled"
          THEN /\ lifecycle' = "disabled"
               /\ GoTo(c, "cancelScheduled.take")
          ELSE /\ lifecycle' = lifecycle
               /\ GoTo(c, "idle")
    /\ UNCHANGED <<scheduledTask, fut, nextId, newTask, victim, opsLeft>>

CloseSet(c) ==
    /\ pc[c] = "close.set"
    /\ Mark(c, "close(): state.set(CLOSED)")
    /\ lifecycle' = "closed"
    /\ GoTo(c, "cancelScheduled.take")
    /\ UNCHANGED <<scheduledTask, fut, nextId, newTask, victim, opsLeft>>

\* cancelScheduledTask(): scheduledTask.getAndSet(null)
CancelScheduledTake(c) ==
    /\ pc[c] = "cancelScheduled.take"
    /\ Mark(c, "cancelScheduledTask(): scheduledTask.getAndSet(null)")
    /\ victim' = [victim EXCEPT ![c] = scheduledTask]
    /\ scheduledTask' = NONE
    /\ GoTo(c, IF scheduledTask = NONE THEN "cancelScheduled.ensure" ELSE "cancelScheduled.cancel")
    /\ UNCHANGED <<lifecycle, fut, nextId, newTask, opsLeft>>

\* cancelScheduledTask(): cancel(taskToCancel)
CancelScheduledCancel(c) ==
    /\ pc[c] = "cancelScheduled.cancel"
    /\ Mark(c, "cancelScheduledTask(): cancel(taskToCancel)")
    /\ CancelFuture(victim[c])
    /\ GoTo(c, "cancelScheduled.ensure")
    /\ UNCHANGED <<lifecycle, scheduledTask, nextId, newTask, victim, opsLeft>>

CancelScheduledEnsure(c) ==
    /\ pc[c] = "cancelScheduled.ensure"
    /\ Mark(c, "cancelScheduledTask(): reconcileSchedule()")
    /\ IF /\ IsEnabled
          /\ ~(scheduledTask \in Pending)
          THEN /\ lifecycle' = "disabled"
          ELSE /\ lifecycle' = lifecycle
    /\ GoTo(c, "idle")
    /\ UNCHANGED <<scheduledTask, fut, nextId, newTask, victim, opsLeft>>

(***************************************************************************)
(* Scheduler: a pending future fires and its execute() runs on a worker    *)
(***************************************************************************)

Fire(w, f) ==
    /\ pc[w] = "idle" /\ f \in Pending
    /\ Mark(w, "the scheduler fires a pending future: execute() starts on a worker")
    /\ fut' = [fut EXCEPT ![f] = "fired"]
    /\ scheduledTask' = IF scheduledTask = f THEN NONE ELSE scheduledTask
    /\ GoTo(w, "execute.check")
    /\ UNCHANGED <<lifecycle, nextId, newTask, victim, opsLeft>>

(***************************************************************************)
(* execute()                                                               *)
(***************************************************************************)

\* if (isDisabled()) { return; }
ExecuteCheck(t) ==
    /\ pc[t] = "execute.check"
    /\ Mark(t, "execute(): if (isDisabled())")
    /\ GoTo(t, IF IsEnabled THEN "execute.run" ELSE "idle")
    /\ UNCHANGED <<lifecycle, scheduledTask, fut, nextId, newTask, victim, opsLeft>>

\* try { refreshTask } catch (...) { } finally { scheduleNext(); }
ExecuteRun(t) ==
    /\ pc[t] = "execute.run"
    /\ Mark(t, "execute(): refreshTask runs")
    /\ GoTo(t, "execute.dropDone")
    /\ UNCHANGED <<lifecycle, scheduledTask, fut, nextId, newTask, victim, opsLeft>>

ExecuteDropDone(t) ==
    /\ pc[t] = "execute.dropDone"
    /\ Mark(t, "execute(): clear done scheduledTask before scheduleNext")
    /\ scheduledTask' = IF /\ scheduledTask # NONE
                              /\ fut[scheduledTask] = "fired"
                           THEN NONE
                           ELSE scheduledTask
    /\ GoTo(t, "next.check")
    /\ UNCHANGED <<lifecycle, fut, nextId, newTask, victim, opsLeft>>

(***************************************************************************)
(* scheduleNext()                                                          *)
(***************************************************************************)

\* if (isDisabled()) { return; }
NextCheck(t) ==
    /\ pc[t] = "next.check"
    /\ Mark(t, "scheduleNext(): if (isDisabled())")
    /\ GoTo(t, IF IsEnabled THEN "next.schedule" ELSE "idle")
    /\ UNCHANGED <<lifecycle, scheduledTask, fut, nextId, newTask, victim, opsLeft>>

\* ScheduledFuture<?> newTask = executor.schedule(this::execute, ...);
NextSchedule(t) ==
    /\ pc[t] = "next.schedule"
    /\ Mark(t, "scheduleNext(): executor.schedule(this::execute, ...)")
    /\ nextId <= MaxFutures
    /\ fut' = [fut EXCEPT ![nextId] = "pending"]
    /\ newTask' = [newTask EXCEPT ![t] = nextId]
    /\ nextId' = nextId + 1
    /\ GoTo(t, "next.checkEnabled")
    /\ UNCHANGED <<lifecycle, scheduledTask, victim, opsLeft>>

\* if (isEnabled()) { ... } else { cancel(newTask); }
NextCheckEnabled(t) ==
    /\ pc[t] = "next.checkEnabled"
    /\ Mark(t, "scheduleNext(): if (isEnabled())")
    /\ GoTo(t, IF IsEnabled THEN "next.publish" ELSE "next.cancelImmediate")
    /\ UNCHANGED <<lifecycle, scheduledTask, fut, nextId, newTask, victim, opsLeft>>

\* scheduledTask.getAndSet(newTask);
NextPublish(t) ==
    /\ pc[t] = "next.publish"
    /\ Mark(t, "scheduleNext(): scheduledTask.getAndSet(newTask)")
    /\ LET prev == scheduledTask IN
          /\ scheduledTask' = newTask[t]
          /\ fut' = IF prev # NONE /\ prev # newTask[t] /\ prev \in Pending
                      THEN [fut EXCEPT ![prev] = "cancelled"]
                      ELSE fut
    /\ GoTo(t, "next.recheck")
    /\ UNCHANGED <<lifecycle, nextId, newTask, victim, opsLeft>>

\* if (isDisabled()) { ... }
NextRecheck(t) ==
    /\ pc[t] = "next.recheck"
    /\ Mark(t, "scheduleNext(): reconcileSchedule()")
    /\ IF ~IsEnabled
          THEN /\ GoTo(t, "next.take")
               /\ UNCHANGED <<lifecycle, scheduledTask, fut, nextId, newTask, victim, opsLeft>>
          ELSE IF scheduledTask \in Pending
                  THEN /\ GoTo(t, "idle")
                       /\ UNCHANGED <<lifecycle, scheduledTask, fut, nextId, newTask, victim, opsLeft>>
                  ELSE /\ lifecycle' = "disabled"
                       /\ scheduledTask' = NONE
                       /\ GoTo(t, "idle")
                       /\ UNCHANGED <<fut, nextId, newTask, victim, opsLeft>>

\* if (scheduledTask.compareAndSet(newTask, null)) { cancel(newTask); }
NextTake(t) ==
    /\ pc[t] = "next.take"
    /\ Mark(t, "scheduleNext(): scheduledTask.compareAndSet(newTask, null)")
    /\ IF scheduledTask = newTask[t]
          THEN /\ scheduledTask' = NONE
               /\ GoTo(t, "next.cancelOrphan")
          ELSE /\ scheduledTask' = scheduledTask
               /\ GoTo(t, "idle")
    /\ UNCHANGED <<lifecycle, fut, nextId, newTask, victim, opsLeft>>

NextCancelOrphan(t) ==
    /\ pc[t] = "next.cancelOrphan"
    /\ Mark(t, "scheduleNext(): cancel(newTask) for the orphan")
    /\ CancelFuture(newTask[t])
    /\ GoTo(t, "idle")
    /\ UNCHANGED <<lifecycle, scheduledTask, nextId, newTask, victim, opsLeft>>

NextCancelImmediate(t) ==
    /\ pc[t] = "next.cancelImmediate"
    /\ Mark(t, "scheduleNext(): cancel(newTask) after it was disabled before publishing")
    /\ CancelFuture(newTask[t])
    /\ GoTo(t, "idle")
    /\ UNCHANGED <<lifecycle, scheduledTask, nextId, newTask, victim, opsLeft>>

\* Nothing is left to do (also used when MaxFutures is exhausted).
Done ==
    /\ \A c \in Clients : opsLeft[c] = 0 \/ pc[c] /= "idle"
    /\ UNCHANGED vars

Next ==
    \/ \E c \in Clients : CallEnable(c)
    \/ \E c \in Clients : CallDisable(c)
    \/ \E c \in Clients : CallClose(c)
    \/ \E c \in Clients : EnableCas(c)
    \/ \E c \in Clients : DisableCas(c)
    \/ \E c \in Clients : CloseSet(c)
    \/ \E c \in Clients : CancelScheduledTake(c)
    \/ \E c \in Clients : CancelScheduledCancel(c)
    \/ \E c \in Clients : CancelScheduledEnsure(c)
    \/ \E w \in Workers, f \in FutureIds : Fire(w, f)
    \/ \E t \in Threads : ExecuteCheck(t)
    \/ \E t \in Threads : ExecuteRun(t)
    \/ \E t \in Threads : ExecuteDropDone(t)
    \/ \E t \in Threads : NextCheck(t)
    \/ \E t \in Threads : NextSchedule(t)
    \/ \E t \in Threads : NextCheckEnabled(t)
    \/ \E t \in Threads : NextPublish(t)
    \/ \E t \in Threads : NextRecheck(t)
    \/ \E t \in Threads : NextTake(t)
    \/ \E t \in Threads : NextCancelOrphan(t)
    \/ \E t \in Threads : NextCancelImmediate(t)

Spec == Init /\ [][Next]_vars

(***************************************************************************)
(* Properties. Each one is checked only when no thread is inside one of    *)
(* the methods above, because while a method runs the state is allowed to  *)
(* be in between.                                                          *)
(***************************************************************************)

TypeOK ==
    /\ lifecycle \in LifecycleStates
    /\ scheduledTask \in {NONE} \union FutureIds
    /\ fut \in [FutureIds -> {"unused", "pending", "cancelled", "fired"}]
    /\ nextId \in 1..(MaxFutures + 1)
    /\ pc \in [Threads -> {"idle", "enable.cas", "disable.cas", "close.set",
                           "cancelScheduled.take", "cancelScheduled.cancel", "cancelScheduled.ensure",
                           "execute.check", "execute.run", "execute.dropDone", "next.check",
                           "next.schedule", "next.checkEnabled", "next.publish",
                           "next.recheck", "next.take", "next.cancelOrphan",
                           "next.cancelImmediate"}]

\* Once disable() or close() has returned and nothing else is running, no
\* future of this task is still waiting to fire.
NoFutureLeftAfterDisable ==
    (Quiescent /\ ~IsEnabled) => Pending = {}

\* While the task is enabled and nothing else is running, at most one future
\* is waiting to fire: the task never runs two chains of executions.
AtMostOneFutureWhileEnabled ==
    (Quiescent /\ IsEnabled) => Cardinality(Pending) <= 1

\* While the task is enabled and nothing else is running, its next execution
\* is scheduled and scheduledTask points to it, so disable() can cancel it.
NextExecutionTrackedWhileEnabled ==
    (Quiescent /\ IsEnabled) => (scheduledTask \in Pending /\ Pending = {scheduledTask})

=============================================================================