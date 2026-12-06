# Reproducers for the 2026-12-06 nightly failures (fork only)

- `process/ProcStart.scala`: concurrent process starts (ProcessTest). Sandbox
  program, `sandbox3/run <script> [threads] [iterations] [rounds] [timeout]`.
- `shutdown/ThreadsJoinBusy.scala` + `shutdown/shutdown_loop.py`: SIGTERM lost
  during a collection on macOS. `shutdown_loop.py <binary> [rounds] [parallel]
  [exit_wait] [program args]`.
- `gc/GcLoopStarvation.scala`: a `System.gc()` loop starving a mutator.
  `sandbox3/run [liveMB] [iterations] [timeout]`.

Workflows `.github/workflows/repro-*.yml` run them on pushes to `repro/<name>-*`.
