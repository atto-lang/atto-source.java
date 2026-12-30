#!/bin/sh
set -eu
cd "$(dirname "$0")"
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
compile() {
  dest=$1
  shift
  java -m jdk.compiler/com.sun.tools.javac.Main -source 21 -target 21 -Xlint:all -Werror -d "$dest" "$@"
}
mkdir "$d/build" "$d/test"
compile "$d/build" Rir2Emitter.java Rir2TestBuild.java
java -cp "$d/build" Rir2TestBuild "$d"
compile "$d/test" Rir2Test.java "$d/Profiles.java" "$d/Rir2.java" "$d"/w*/Rir2.java
java -Xint -cp "$d/test" Profiles
java -cp "$d/test" Profiles
echo "60 profiles x 128 inputs passed in both JVM modes"
