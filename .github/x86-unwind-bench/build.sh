#!/bin/sh
# usage: build.sh <cc> <cxx> <harness-fp-flag> <out> [cached.c]
set -e
CC=$1; CXX=$2; FP=$3; OUT=$4; CACHED=${5:-cached_stub.c}
D="-D_LIBUNWIND_IS_NATIVE_ONLY -DNDEBUG -Ilibunwind -O2 -g"
OBJ=obj-$(basename $OUT); mkdir -p $OBJ
$CXX $D -std=c++17 -fno-exceptions -fno-rtti -funwind-tables -fno-omit-frame-pointer -c libunwind/libunwind.cpp -o $OBJ/libunwind.o
$CC $D -std=gnu11 -fno-omit-frame-pointer -funwind-tables -c libunwind/UnwindLevel1.c -o $OBJ/l1.o
$CC $D -std=gnu11 -fno-omit-frame-pointer -funwind-tables -c libunwind/UnwindLevel1-gcc-ext.c -o $OBJ/l1g.o
$CC $D -c libunwind/UnwindRegistersSave.S -o $OBJ/save.o
$CC $D -c libunwind/UnwindRegistersRestore.S -o $OBJ/restore.o
$CC $D $FP -funwind-tables -c bench.c -o $OBJ/bench.o
$CC $D -fno-omit-frame-pointer -c fpwalk.c -o $OBJ/fpwalk.o
$CXX $D -std=c++17 -fno-exceptions -fno-rtti -fno-omit-frame-pointer -c $CACHED -o $OBJ/cached.o
$CXX -o $OUT $OBJ/*.o -lpthread
