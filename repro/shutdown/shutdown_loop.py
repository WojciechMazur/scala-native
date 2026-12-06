#!/usr/bin/env python3
"""Reproducer for scripted platform-specific/shutdown `runTestThreadsJoin`.

Mirrors checkThreadsJoin from the test's build.sbt and reports which of its
assertions trips.

usage: shutdown_loop.py <binary> [rounds=50] [parallel=4] [exit_wait=1.0]
"""
import collections
import concurrent.futures
import re
import subprocess
import sys
import tempfile
import time

binary = sys.argv[1]
rounds = int(sys.argv[2]) if len(sys.argv) > 2 else 50
parallel = int(sys.argv[3]) if len(sys.argv) > 3 else 4
exit_wait = float(sys.argv[4]) if len(sys.argv) > 4 else 1.0
extra_args = sys.argv[5:]


def dump_stacks(pid):
    """Thread stacks of a process that did not exit in time (macOS only)."""
    try:
        res = subprocess.run(
            ["sample", str(pid), "1"], capture_output=True, text=True, timeout=60
        )
        graph = res.stdout.split("Total number in stack")[0]
        print(f"--- sample of {pid} (exit status {res.returncode}) ---")
        print("\n".join(line[:220] for line in graph.splitlines()))
        print(res.stderr[-500:])
    except Exception as e:  # tool missing, process already gone
        print(f"--- sample of {pid} failed: {e!r} ---")
    sys.stdout.flush()


def check(join_in_main):
    out = tempfile.TemporaryFile()
    err = tempfile.TemporaryFile()
    proc = subprocess.Popen(
        [binary, "--join" if join_in_main else ""] + extra_args, stdout=out, stderr=err
    )
    time.sleep(3)

    def output():
        out.seek(0)
        err.seek(0)
        return out.read().decode(errors="replace"), err.read().decode(errors="replace")

    if proc.poll() is not None:
        return "died-within-3s", proc.returncode, None, *output()
    start = time.monotonic()
    proc.terminate()
    late = None
    try:
        proc.wait(exit_wait)
    except subprocess.TimeoutExpired:
        dump_stacks(proc.pid)
        try:
            proc.wait(30)
            late = time.monotonic() - start
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
            return "hung-after-destroy", proc.returncode, None, *output()
    took = time.monotonic() - start
    stdout, stderr = output()
    if late is not None:
        return "not-exited-within-limit", proc.returncode, late, stdout, stderr
    # Runtime exits with 128 + SIGTERM; anything else is a crash or lost status
    if proc.returncode != 143:
        return f"exit-code-{proc.returncode}", proc.returncode, took, stdout, stderr
    hooks = re.findall(r"On shutdown:(\d)", stdout)
    if len(hooks) != 8 or len(set(hooks)) != 8:
        return f"hooks-{len(hooks)}", proc.returncode, took, stdout, stderr
    return "ok", proc.returncode, took, stdout, stderr


results = collections.Counter()
slowest = 0.0
with concurrent.futures.ThreadPoolExecutor(parallel) as pool:
    jobs = [pool.submit(check, i % 2 == 0) for i in range(rounds)]
    for i, job in enumerate(jobs):
        kind, code, took, stdout, stderr = job.result()
        results[kind] += 1
        if took:
            slowest = max(slowest, took)
        if kind != "ok":
            join = "--join" if i % 2 == 0 else "no-join"
            print(f"[{i} {join}] {kind} exit={code} took={took}")
            print(f"   stdout tail: {stdout[-300:]!r}")
            print(f"   stderr tail: {stderr[-600:]!r}")
            sys.stdout.flush()

print(f"RESULT rounds={rounds} parallel={parallel} exit_wait={exit_wait} "
      f"slowest_exit={slowest:.3f}s {dict(results)}")
sys.exit(0 if set(results) <= {"ok"} else 1)
