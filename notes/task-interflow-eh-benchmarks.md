# Task: measure the cost and the gain of interflow exception-handler optimization (scala-native#5456)

## Before starting

Another session is running benchmarks on this machine. Do not start any build, link or benchmark until it is done: check for running `sbt`, `java` and benchmark processes and the load average, and wait until the machine is idle. Run nothing else in parallel while measuring.

## What is being measured

PR https://github.com/scala-native/scala-native/pull/5456 makes interflow (the release-mode optimizer in `tools/src/main/scala/scala/scalanative/interflow/`) optimize methods that have exception handlers, instead of skipping them. It resolves #1513.

- PR branch: `interflow-exception-handlers` in the fork `WojciechMazur/scala-native`, head `9fd1f2aa4`.
- Baseline: the commit of `scala-native/scala-native` `main` the branch is rebased on, `fe8210b15` (`git merge-base` of the two).

Compare exactly these two commits. Use two separate git worktrees so that nothing is rebuilt between runs, and do not let sbt share stale outputs between them (sbt 2 caches actions globally; give each worktree its own cache directory, for example with `Global / localCacheDirectory` in an untracked `local-cache.sbt`).

The numbers currently in the PR description were measured at an older commit (`944475ccf`) on a loaded laptop and must be replaced.

## Deliverables

### 1. Build-time and memory overhead of the optimizer

For baseline and PR, in `release-fast` and `release-full`:

- Wall time of the "Optimizing" phase and of the whole link, as logged by the build (`[info] Optimizing (release-full mode) (N ms)`, `Total (N ms)`).
- Peak memory of the linking JVM (peak RSS with `/usr/bin/time`, or max heap used from GC logs; say which).

Link at least two programs: the in-tree benchmarks binary (`benchmarks/nativeLink`, mode set through `nativeConfig`) and the unit-tests binary (`tests3/Test/nativeLink` with `SCALANATIVE_MODE=release-fast` / `release-full`), which is the large one. Repeat each link at least 3 times, alternating baseline and PR, and report the fastest and the spread. Discard the first link of each worktree (cold JVM and caches).

Also measure one link with debug information preserved in release-full (`nativeConfig ~= { _.withSourceLevelDebuggingConfig(_.enableAll) }`): that path was quadratic in the PR until recently and is the most likely place for a remaining regression.

### 2. Run-time performance

Use the in-tree benchmark project (`benchmarks/`, run with `sbt "benchmarks/run <filter> -wi 3 -i 5 -f 1"`, suites listed in `benchmarks/src/main/scala/Benchmarks.scala`; it links in release-full by default).

- Run the existing suites on both commits, at least `runtime.Exceptions`, `runtime.Monitors`, `runtime.Boxing`, `runtime.Dispatch`, to catch regressions in code without handlers as well.
- The existing suites do not cover what the PR targets. Add a new suite (for example `runtime.ExceptionalFlow`, registered in `Benchmarks.scala`) with one benchmark per pattern below, each next to a hand-written baseline without handlers that shows what an ideal optimizer would produce:
  - `try`/`finally` around a loop, and `try`/`finally` per loop element
  - `try`/`catch` that never throws; throw and catch in the same method; throw in an inlined callee caught by the caller; catch inside a callee
  - `scala.util.Try` (not throwing, throwing, a `map` chain)
  - `scala.util.Using.resource` and `Using.Manager`
  - `scala.util.boundary`/`break`: in a `while` loop, in a `foreach`, break taken
  - `scala.util.control.Breaks`, plain and nested
  - `synchronized` on a counter (monitor enter/exit is a `try`/`finally`)
  - `Zone.acquire`
- Run the new suite in both `release-fast` and `release-full`. Interleave baseline and PR binaries over at least 4 rounds and report the fastest round and the spread per benchmark, plus the geometric mean of the speedups per mode.
- Report code size of the linked binaries as well.

Two things from the old measurement need an explanation, not just a number: a handler-free `synchronized` baseline loop was about 14% slower with the PR in release-fast, and `try`/`finally` around a loop lost in release-fast a gain it had earlier. If they reproduce, find out why (compare the optimized NIR or the LLVM IR of the benchmark method between the two commits).

### 3. Report

A short report with the tables, the machine (CPU, cores, RAM, OS, clang version), the exact commits, and the exact commands, so the run can be repeated. State plainly anything that got slower or bigger and anything that could not be measured.

Then update the "Benchmarks" section of the description of PR #5456 with the new numbers (keep it short: one line of setup, the release-full table, one line for release-fast, one line for build time and memory). If the new benchmark suite is worth keeping, push it as one extra commit on the PR branch; otherwise leave it out of the PR and say where it is.

## Constraints

- Do not change the optimizer in this task. If the measurements point at a problem, describe it with the evidence and stop there.
- No force-push to the PR branch; add commits only.
- Commit messages and the PR description carry no attribution lines.
