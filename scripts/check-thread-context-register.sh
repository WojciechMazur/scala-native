#!/usr/bin/env bash
# Checks a linked AArch64 binary built with a thread context register, see
# nativelib/src/main/resources/scala-native/threadContext.h:
#  - only the functions that load the register write x28, and no other
#    function saves and restores it, as a frame that is live while a
#    continuation moves to another thread would bring back the context of the
#    previous one;
#  - no Scala function reads the thread pointer, so it cannot keep the address
#    of a thread-local across a suspend.
#
# usage: check-thread-context-register.sh <binary> [objdump]
set -euo pipefail

binary=${1:?usage: $0 <binary> [objdump]}
objdump=${2:-${LLVM_OBJDUMP:-llvm-objdump}}

# Functions that may write x28:
#  - the entries of Scala functions called from C, which load and give back the
#    register;
#  - the safepoint trampoline and the unwinder, which restore the registers of
#    the frame they return to on the same thread;
#  - setjmp of the multi-shot continuations does not write it, its longjmp
#    keeps it;
#  - the GC functions that spill every callee-saved register with
#    __builtin_unwind_init (clang 18 includes reserved ones): they give back the
#    value of their own thread, no continuation is suspended in them.
allowed='^<(scalanative_threadContext_((enter|leave)(Foreign)?|resync)|Synchronizer_yield|Heap_[Cc]ollect(\.llvm\.[0-9]+)?|scalanative_gc_safepoint_poll_trampoline|__libunwind_Registers_arm64_jumpto|_?_?unw_resume.*|.*Registers_arm64.*jumpto.*)>:$'

"$objdump" -d --no-show-raw-insn "$binary" | awk -v allowed="$allowed" '
  /^[0-9a-f]+ <.*>:$/ { fn = $2; next }
  /^ *[0-9a-f]+:/ {
    ins = $2
    ops = $0
    sub(/^ *[0-9a-f]+:[ \t]+[a-z0-9.]+[ \t]*/, "", ops)
    n = split(ops, op, ",")
    gsub(/^ +| +$/, "", op[1])
    if (n > 1) gsub(/^ +| +$/, "", op[2])
    writes = 0
    # Loads of a pair write both of the first two operands, every other
    # instruction that is not a store or a compare its first one.
    if (ins == "ldp" || ins == "ldpsw") {
      if (op[1] ~ /^[xw]28$/ || op[2] ~ /^[xw]28$/) writes = 1
    } else if (ins !~ /^(st|cmp|cmn|tst|b|cb|tb|ccm|prfm|msr)/) {
      if (op[1] ~ /^[xw]28$/) writes = 1
    }
    # Pre- and post-indexed addressing writes the base register.
    if (ops ~ /\[x28[^\]]*\]!/ || ops ~ /\[x28\], *#/) writes = 1
    if (writes && fn !~ allowed) {
      printf "x28 is written in %s %s\n", fn, $0
      failed = 1
    }
    if (ins ~ /^(stp|str|stur)$/ && ops ~ /(^|[ ,])x28,.*\[sp/ && fn !~ allowed) {
      printf "x28 is saved on the stack in %s %s\n", fn, $0
      failed = 1
    }
    if (fn ~ /^<_SM/ && ops ~ /TPIDR_EL0/ && ins == "mrs") {
      printf "thread pointer is read in %s %s\n", fn, $0
      failed = 1
    }
    if (ops ~ /(^|[ ,\[])x28([\],]|$)/) uses[fn] = 1
  }
  END {
    count = 0
    for (f in uses) if (f ~ /^<_SM/) count++
    printf "%d Scala functions use x28\n", count
    exit failed
  }
'
