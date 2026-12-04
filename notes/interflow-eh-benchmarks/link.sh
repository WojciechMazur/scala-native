#!/bin/bash
# Links the suite for one Scala Native version and build mode into bin/bench-<version>-<mode>.
# usage: link.sh <scala-native-version> <release-fast|release-full|release-size|debug>
set -euo pipefail
cd "$(dirname "$0")"
version=$1 mode=$2
name="bench-${version}-${mode}"
mkdir -p bin logs
./set-native-version.sh "$version"
echo "$mode" > mode.conf
# The sbt server keeps the previously loaded Scala Native tools; never reuse it.
sbt -batch shutdown > /dev/null 2>&1 || true
rm -rf target/out bench/target
timeout 3600 sbt -batch "reload; benchNative/clean; benchNative/Jmh/nativeLink" > "logs/link-$name.log" 2>&1 \
  || { echo "link $name failed, see logs/link-$name.log"; exit 1; }
cp target/out/native0.5/scala-3.10.0/bench/bench "bin/$name"
echo "linked bin/$name"
