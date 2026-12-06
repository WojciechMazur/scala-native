#!/usr/bin/env bash
# Cost of keeping frame pointers on x86_64 in code that does not throw:
# the benchmarks suites with SCALANATIVE_FRAME_POINTERS=0 vs 1, then sizes.
set -uo pipefail
OUT=${RUNNER_TEMP:-/tmp}/x86-results
mkdir -p "$OUT"
SBT="sbt --server -J-Xmx3g"
SUITES="GameOfLife Sorting MapMicro GCBench Dispatch Allocation Boxing Arrays Strings Monitors"
for round in 1 2; do
  for FP in 0 1; do
    export SCALANATIVE_FRAME_POINTERS=$FP
    echo "::group::round $round FP=$FP"
    $SBT 'benchmarks/clean' "benchmarks/run $SUITES -wi 3 -i 5 -f 1" 2>&1 |
      tee "$OUT/general-r$round-fp$FP.log" | grep -E "^\[info\] [A-Za-z].*(avgt|thrpt)|Benchmark  " | tee "$OUT/general-r$round-fp$FP.txt"
    BIN=$(find target/out -path '*benchmarks*' -type f -perm -u+x -name 'benchmarks*' | grep -v '\.' | head -1)
    echo "binary=$BIN" | tee -a "$OUT/size.txt"
    ls -l "$BIN" | tee -a "$OUT/size.txt"; size "$BIN" 2>/dev/null | tee -a "$OUT/size.txt"
    echo "::endgroup::"
  done
done
