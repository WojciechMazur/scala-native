#!/usr/bin/env bash
# Prototype measurements on real x86_64 hardware (Linux, Intel macOS).
set -uo pipefail
OS=$(uname -s)
OUT=${RUNNER_TEMP:-/tmp}/x86-results
mkdir -p "$OUT"
# --server: no thin client, whose long-lived server would keep the first
# environment (SCALANATIVE_FRAME_POINTERS) for later builds
SBT="sbt --server -J-Xmx3g"
command -v timeout >/dev/null || timeout() { local t=$1; shift; perl -e 'alarm shift; exec @ARGV' "$t" "$@"; }
LU=nativelib/src/main/resources/scala-native/platform/posix/libunwind

echo "::group::C microbenchmark"
( cd .github/x86-unwind-bench && cp -r ../../$LU ./libunwind &&
  ./build.sh clang clang++ -fomit-frame-pointer ./bench-nofp &&
  ./build.sh clang clang++ -fno-omit-frame-pointer ./bench-fp &&
  echo "--- harness without frame pointers"; ./bench-nofp 3;
  echo "--- harness with frame pointers"; ./bench-fp ) 2>&1 | grep -v warning | tee "$OUT/cbench.txt"
if [[ $OS == Linux ]] && command -v perf >/dev/null; then
  ( cd .github/x86-unwind-bench && sudo perf record -q -g -o /tmp/p.data ./bench-nofp 1 >/dev/null 2>&1 &&
    sudo perf report -i /tmp/p.data --no-children --stdio --percent-limit 1.5 -g none 2>/dev/null | grep -v '^#' | grep -v '^$' | cut -c1-200 | head -30 ) | tee "$OUT/cperf.txt"
fi
echo "::endgroup::"

for FP in 0 1; do
  echo "::group::sandbox FP=$FP"
  export SCALANATIVE_FRAME_POINTERS=$FP
  $SBT 'set sandbox.forBinaryVersion("3")/nativeConfig ~= (_.withMode(scala.scalanative.build.Mode.releaseFast).withMultithreading(true))' sandbox3/clean sandbox3/nativeLink 2>&1 | tee "$OUT/link-fp$FP.txt" | grep -E 'error|Linking|Total|success'
  BIN=$(find target/out -path '*sandbox*' -name sandbox -type f | head -1)
  cp "$BIN" "$OUT/sandbox-fp$FP"
  ls -l "$BIN" | tee -a "$OUT/size.txt"
  size "$BIN" 2>/dev/null | tee -a "$OUT/size.txt"
  timeout 120 "$BIN" trace 2>&1 | tee "$OUT/trace-fp$FP.txt"
  timeout 300 "$BIN" so 2>&1 | tee "$OUT/so-fp$FP.txt"; echo "so exit=$?" | tee -a "$OUT/so-fp$FP.txt"
  for r in 1 2 3; do timeout 300 "$BIN" bench; done 2>&1 | tee "$OUT/bench-fp$FP.txt"
  echo "::endgroup::"
done

echo "::group::interleaved bench"
for r in 1 2 3; do for FP in 0 1; do echo "FP=$FP"; timeout 300 "$OUT/sandbox-fp$FP" bench; done; done 2>&1 | tee "$OUT/bench-interleaved.txt"
echo "::endgroup::"

echo "::group::unit tests FP=1"
export SCALANATIVE_FRAME_POINTERS=1 SCALANATIVE_MODE=release-fast
$SBT 'tests3/testOnly *FramePointerWalkTest *StackOverflowTest *StackOverflowExceptionHandlingTest *ThrowableTest *StackTrace* *ExceptionTest* *VirtualThread*' 2>&1 | grep -E "Test run|Failed|failed|error|Passed|passed|crash|signal|AssumptionViolated" | tee "$OUT/tests-fp1.txt"
echo "::endgroup::"

echo "::group::benchmarks Exceptions"
for FP in 0 1; do
  export SCALANATIVE_FRAME_POINTERS=$FP
  echo "FP=$FP"
  $SBT 'benchmarks/clean' 'benchmarks/run Exceptions -wi 3 -i 5 -f 1' 2>&1 | grep -E "Benchmark|Exceptions\." | tee -a "$OUT/jmh.txt"
done
echo "::endgroup::"
