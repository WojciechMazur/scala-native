#!/bin/bash
# Runs linked binaries alternately to spread machine noise.
# usage: [ROUNDS=2] [OPTS=...] run-interleaved.sh <out-prefix-per-binary: name...>   (binaries bin/bench-<name>)
set -u
cd "$(dirname "$0")"
OPTS="${OPTS:--wi 3 -i 5 -w 1s -r 1s -f 1} -t 1"
mkdir -p results logs
for round in $(seq 1 ${ROUNDS:-2}); do
  for v in "$@"; do
    echo "== round $round $v $(date +%H:%M:%S) load $(sysctl -n vm.loadavg)"
    ./bin/bench-$v $OPTS -rf json -rff results/$v-r$round.json ${FILTER:-ehbench} > logs/run-$v-r$round.log 2>&1 || echo "   failed: logs/run-$v-r$round.log"
  done
done
echo "== done $(date +%H:%M:%S)"
