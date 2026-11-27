#!/usr/bin/env bash
#
# Compiles and runs the protocol self-test on the JVM (no device required).
# Covers the Android-free classes: Wire, Reassembler, ControlClient, VideoReceiver.
#
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export JAVA_HOME="${DS_JAVA_HOME:-/usr/lib/jvm/java-17-openjdk}"
export PATH="$JAVA_HOME/bin:$PATH"

OUT="$ROOT/build/selftest"
rm -rf "$OUT"
mkdir -p "$OUT"

javac --release 17 -encoding UTF-8 -d "$OUT" \
    "$ROOT/src/org/diankuang/dscreen/Wire.java" \
    "$ROOT/src/org/diankuang/dscreen/Reassembler.java" \
    "$ROOT/src/org/diankuang/dscreen/ControlClient.java" \
    "$ROOT/src/org/diankuang/dscreen/VideoReceiver.java" \
    "$ROOT/selftest/ProtocolSelfTest.java"

java -cp "$OUT" ProtocolSelfTest
