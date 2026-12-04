#!/bin/bash
# Publishes Scala Native at a commit to ~/.ivy2/local as <baseVersion>-<label>-SNAPSHOT.
# usage: publish-native.sh <commit> <label> [tools]
#   tools: republish only the toolchain (nir, util, tools) — enough after linker-only changes
set -euo pipefail
W=/Users/wmazur/projects/scala-native/scala-native/.claude/worktrees/interflow-bench-publish
LOGS=$(cd "$(dirname "$0")" && pwd)/logs
mkdir -p "$LOGS"
cd "$W"
git checkout -q -- project/ScalaNativeBuildInfo.scala
git switch -q --detach "$1"
trap 'git checkout -q -- project/ScalaNativeBuildInfo.scala' EXIT
BASE=$(sed -n 's/.*private val baseVersion = "\([0-9.]*\)".*/\1/p' project/ScalaNativeBuildInfo.scala)
sed -i '' "s/private val baseVersion = \"$BASE\"/private val baseVersion = \"$BASE-$2\"/" project/ScalaNativeBuildInfo.scala
grep -q "$BASE-$2" project/ScalaNativeBuildInfo.scala
echo "$2 $BASE-$2-SNAPSHOT $(git rev-parse HEAD) $(date)" >> "$LOGS/published.txt"
echo "Global / localCacheDirectory := (ThisBuild / baseDirectory).value / \"target\" / \"$2-action-cache\"" > local-cache.sbt
if [ "${3:-}" = tools ]; then
  ENABLE_JVM_OPTIMIZER=1 timeout 3600 sbt -batch "++3.8.4; nirJVM3/publishLocal; utilJVM3/publishLocal; toolsJVM3/publishLocal" > "$LOGS/publish-$2-tools.log" 2>&1 \
    || { echo "tools publish of $1 failed, see $LOGS/publish-$2-tools.log"; exit 1; }
else
  rm -rf target/out
  ENABLE_JVM_OPTIMIZER=1 timeout 7200 sbt -batch "++3.8.4; publishLocal" \
    "++3.10.0; nscplugin3/publishLocal; scalalib3/publishLocal; scala3lib3/publishLocal" > "$LOGS/publish-$2.log" 2>&1 \
    || { echo "publish of $1 failed, see $LOGS/publish-$2.log"; exit 1; }
fi
echo "published $1 as $BASE-$2-SNAPSHOT"
