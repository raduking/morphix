#!/usr/bin/env python3
"""Runs the TLC model checker on ReschedulingTask.tla, one property at a time.

Usage:
  ./check.py                  check every property, report each one
  ./check.py --mutants        also prove that each property can fail: apply each broken variant
                              of the model and require that its property is reported as violated
  ./check.py --drift          only report whether the Java file changed since the sync commit
  ./check.py --max-ops N      change MaxOps (calls per client thread), default from the .cfg

Exit code: 0 when every property holds or only known findings (known-findings.txt) fail,
1 when a property that is not a known finding fails or a mutant is not caught,
2 on a setup problem, 3 when the Java file changed since the sync commit (--drift only).

Needs Java (any recent JDK) and, on the first run, network access to download tla2tools.jar.
"""
import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
SPEC = "ReschedulingTask.tla"
CFG = "ReschedulingTask.cfg"
JAVA_FILE = "src/main/java/org/morphix/lang/thread/ReschedulingTask.java"

TLA_VERSION = "v1.7.4"
TLA_URL = "https://github.com/tlaplus/tlaplus/releases/download/%s/tla2tools.jar" % TLA_VERSION
TLA_SHA256 = "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"

PROPERTIES = [
    "NoFutureLeftAfterDisable",
    "AtMostOneFutureWhileEnabled",
    "NextExecutionTrackedWhileEnabled",
]

# Broken variants of the model. Each one is the model of the Java code with one safeguard removed.
# name: (what was removed from the Java code, [(model text, broken model text)], property that must fail)
MUTANTS = {
    "no-recheck-after-publish": (
        "scheduleNext() without the second `if (isDisabled())` block that cancels an orphaned task",
        [('THEN /\\ GoTo(t, "next.take")', 'THEN /\\ GoTo(t, "idle")')],
        "NoFutureLeftAfterDisable",
    ),
    "no-cancel-when-disabled-before-publish": (
        "scheduleNext() without `cancel(newTask)` in the branch where the task got disabled before publishing",
        [('/\\ Mark(t, "scheduleNext(): cancel(newTask) after it was disabled before publishing")\n    /\\ CancelFuture(newTask[t])',
          '/\\ Mark(t, "scheduleNext(): cancel(newTask) after it was disabled before publishing")\n    /\\ fut\' = fut')],
        "NoFutureLeftAfterDisable",
    ),
    "disable-does-not-cancel": (
        "cancelScheduledTask() without `cancel(taskToCancel)`",
        [('/\\ Mark(c, "cancelScheduledTask(): cancel(taskToCancel)")\n    /\\ CancelFuture(victim[c])',
          '/\\ Mark(c, "cancelScheduledTask(): cancel(taskToCancel)")\n    /\\ fut\' = fut')],
        "NoFutureLeftAfterDisable",
    ),
    "no-reconcile-after-publish": (
        "scheduleNext() without `reconcileSchedule`",
        [('ELSE IF scheduledTask \\in Pending\n                  THEN /\\ GoTo(t, "idle")\n                       /\\ UNCHANGED <<lifecycle, scheduledTask, fut, nextId, newTask, victim, opsLeft>>\n                  ELSE /\\ lifecycle\' = "disabled"\n                       /\\ scheduledTask\' = NONE\n                       /\\ GoTo(t, "idle")\n                       /\\ UNCHANGED <<fut, nextId, newTask, victim, opsLeft>>',
          'ELSE /\\ GoTo(t, "idle")\n                       /\\ UNCHANGED <<lifecycle, scheduledTask, fut, nextId, newTask, victim, opsLeft>>')],
        "NextExecutionTrackedWhileEnabled",
    ),
}


def read_sync_commit():
    with open(os.path.join(HERE, "SKILL.md")) as f:
        m = re.search(r"^Sync commit: ([0-9a-f]{7,40})", f.read(), re.M)
    return m.group(1) if m else None


def repo_root():
    return subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True).strip()


def drift():
    sync = read_sync_commit()
    if not sync:
        print("No `Sync commit:` line in SKILL.md.")
        return 2
    root = repo_root()
    diff = subprocess.run(["git", "diff", "--stat", sync, "--", JAVA_FILE], cwd=root, text=True, capture_output=True)
    if diff.returncode != 0:
        print("git diff failed: " + diff.stderr.strip())
        return 2
    if diff.stdout.strip():
        print("DRIFT: %s changed since the sync commit %s:" % (JAVA_FILE, sync))
        print(diff.stdout.rstrip())
        print("Compare the changed methods with the model (see SKILL.md, section Coverage) before trusting a pass.")
        return 3
    print("No drift: %s is unchanged since the sync commit %s." % (JAVA_FILE, sync))
    return 0


def tla_jar():
    override = os.environ.get("TLA2TOOLS_JAR")
    if override:
        return override
    cache = os.path.join(os.path.expanduser("~"), ".cache", "morphix", "tla2tools-%s.jar" % TLA_VERSION)
    if not os.path.exists(cache):
        os.makedirs(os.path.dirname(cache), exist_ok=True)
        print("Downloading %s ..." % TLA_URL)
        tmp = cache + ".part"
        urllib.request.urlretrieve(TLA_URL, tmp)
        with open(tmp, "rb") as f:
            digest = hashlib.sha256(f.read()).hexdigest()
        if digest != TLA_SHA256:
            os.remove(tmp)
            raise SystemExit("tla2tools.jar checksum mismatch: " + digest)
        os.replace(tmp, cache)
    return cache


def make_cfg(prop, max_ops, target):
    with open(os.path.join(HERE, CFG)) as f:
        cfg = f.read()
    cfg = re.sub(r"INVARIANTS\n(?:    \w+\n)+", "INVARIANTS\n    TypeOK\n    %s\n" % prop, cfg)
    if max_ops is not None:
        cfg = re.sub(r"MaxOps = \d+", "MaxOps = %d" % max_ops, cfg)
    with open(target, "w") as f:
        f.write(cfg)


def run_tlc(jar, spec_dir, prop, max_ops):
    work = tempfile.mkdtemp(prefix="tlc-")
    try:
        shutil.copy(os.path.join(spec_dir, SPEC), os.path.join(work, SPEC))
        cfg = os.path.join(work, "run.cfg")
        make_cfg(prop, max_ops, cfg)
        out = subprocess.run(
            ["java", "-XX:+UseParallelGC", "-cp", jar, "tlc2.TLC", "-workers", "auto",
             "-metadir", os.path.join(work, "states"), "-config", "run.cfg", SPEC],
            cwd=work, text=True, capture_output=True)
        return out.stdout + out.stderr
    finally:
        shutil.rmtree(work, ignore_errors=True)


def summary(output):
    m = re.search(r"(\d+) states generated, (\d+) distinct states found", output)
    return "%s distinct states" % m.group(2) if m else "no state count"


def violated(output, prop):
    return "Invariant %s is violated" % prop in output


def trace(output):
    """Condensed counterexample: one line per step, then the final state."""
    blocks = re.split(r"^State \d+: ", output, flags=re.M)[1:]
    lines = []
    last_block = ""
    for i, block in enumerate(blocks, 1):
        last_block = block
        m = re.search(r'last = \[thread\s*\|->\s*"?([\w-]+)"?,\s*step\s*\|->\s*"([^"]*)"\]', block, re.S)
        if m and m.group(1) != "-":
            lines.append("  %2d. %-3s %s" % (i, m.group(1), m.group(2)))
    enabled = re.search(r"enabled = (TRUE|FALSE)", last_block)
    sched = re.search(r"scheduledTask = (\d+)", last_block)
    fut = re.search(r"fut = <<([^>]*)>>", last_block)
    if enabled and sched and fut:
        states = [s.strip().strip('"') for s in fut.group(1).split(",")]
        shown = ", ".join("future %d %s" % (i, s) for i, s in enumerate(states, 1) if s != "unused")
        lines.append("  end state: enabled=%s, scheduledTask=%s, %s" % (
            enabled.group(1), "null" if sched.group(1) == "0" else "future " + sched.group(1), shown))
    return "\n".join(lines)


def known_findings():
    path = os.path.join(HERE, "known-findings.txt")
    if not os.path.exists(path):
        return set()
    with open(path) as f:
        return {l.split("#")[0].strip() for l in f if l.split("#")[0].strip()}


def check_properties(jar, max_ops):
    known = known_findings()
    bad = False
    for prop in PROPERTIES:
        out = run_tlc(jar, HERE, prop, max_ops)
        if violated(out, prop):
            tag = "KNOWN FINDING" if prop in known else "VIOLATED"
            print("%s  %s (%s)" % (tag, prop, summary(out)))
            print(trace(out))
            bad = bad or prop not in known
        elif "Model checking completed. No error has been found." in out:
            note = "  <-- listed in known-findings.txt but now holds: remove it from the list" if prop in known else ""
            print("PASS  %s (%s)%s" % (prop, summary(out), note))
        else:
            print("ERROR  %s: TLC did not finish. Last output:" % prop)
            print("\n".join(out.splitlines()[-15:]))
            return 2
    return 1 if bad else 0


def check_mutants(jar, max_ops):
    bad = False
    with open(os.path.join(HERE, SPEC)) as f:
        spec = f.read()
    for name, (what, edits, prop) in MUTANTS.items():
        broken = spec
        for old, new in edits:
            if old not in broken:
                print("ERROR  mutant %s: the model text to break was not found (model changed?)" % name)
                return 2
            broken = broken.replace(old, new, 1)
        work = tempfile.mkdtemp(prefix="mutant-")
        try:
            with open(os.path.join(work, SPEC), "w") as f:
                f.write(broken)
            shutil.copy(os.path.join(HERE, CFG), work)
            # reuse make_cfg/run_tlc against the broken copy
            out = run_tlc_in(jar, work, prop, max_ops)
        finally:
            shutil.rmtree(work, ignore_errors=True)
        if violated(out, prop):
            print("CAUGHT  %s: %s -> %s violated" % (name, what, prop))
        else:
            print("MISSED  %s: %s -> %s still holds" % (name, what, prop))
            bad = True
    return 1 if bad else 0


def run_tlc_in(jar, spec_dir, prop, max_ops):
    return run_tlc(jar, spec_dir, prop, max_ops)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--mutants", action="store_true")
    ap.add_argument("--drift", action="store_true")
    ap.add_argument("--max-ops", type=int)
    args = ap.parse_args()

    if args.drift:
        return drift()
    if shutil.which("java") is None:
        print("java not found on PATH")
        return 2
    jar = tla_jar()
    code = drift()
    code = 0 if code == 3 else code  # drift is a warning here, the run still happens
    result = check_properties(jar, args.max_ops)
    if args.mutants:
        result = max(result, check_mutants(jar, args.max_ops))
    return max(code, result)


if __name__ == "__main__":
    sys.exit(main())
