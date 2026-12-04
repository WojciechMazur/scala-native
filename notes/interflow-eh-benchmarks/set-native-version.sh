#!/bin/bash
# Writes project/plugins.sbt for the given Scala Native version (sbt 2 caches the
# meta-build by file contents, so environment variables do not reach it reliably).
set -eu
cd "$(dirname "$0")"
cat > project/plugins.sbt <<EOT
// Benchmark harness (~/projects/scala-native/scala-benchmark)
addSbtPlugin("io.github.wojciechmazur" % "sbt-microbench" % "1.0.0")
addSbtPlugin("pl.project13.scala" % "sbt-jmh" % "0.4.8")
// Scala Native under test, set by set-native-version.sh
addSbtPlugin("org.scala-native" % "sbt-scala-native" % "$1")
EOT
