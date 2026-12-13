#!/usr/bin/env bash
# Host-side (JVM) tests for the phone bridge's pure-Java logic (operation checks, notification
# ids) on top of the shared classes (shm-bridge/common/src except the Android* classes).
# Runs against the sources with the `shminterop` marker (the prefix is irrelevant here).
#   MUX_TEST_VERBOSE=1 shm-bridge/phone/test/run-tests.sh   -> stack traces
set -euo pipefail
cd "$(dirname "$0")"

OUT="${PHONE_TEST_OUT:-${WORK_DIR:-$HOME/.cache/shm-interop}/bridge-phone-test}"
rm -rf "$OUT"
mkdir -p "$OUT/classes"

COMMON=../../common
javac --release 11 -nowarn -encoding UTF-8 -d "$OUT/classes" \
  ../src/shminterop/shmbridge/phone/PhoneGate.java \
  $(find "$COMMON/src" -name '*.java' ! -name 'Android*.java') \
  "$COMMON/test/src/shminterop/shmbridge/common/TestKit.java" \
  $(find src -name '*.java')

FAILED=0
for t in shminterop.shmbridge.phone.PhoneGateTest; do
  java -Xmx512m -cp "$OUT/classes" "$t" || FAILED=1
done
exit "$FAILED"
