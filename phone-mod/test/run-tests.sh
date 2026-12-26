#!/usr/bin/env bash
# Host-side (JVM) tests for phone-mod:
#   phone-mod/test/run-tests.sh
set -euo pipefail
cd "$(dirname "$0")"

OUT="${PHONEMOD_TEST_OUT:-${WORK_DIR:-$HOME/.cache/shm-interop}/phone-mod-test}"
rm -rf "$OUT"
mkdir -p "$OUT/classes"

javac --release 11 -nowarn -encoding UTF-8 -d "$OUT/classes" \
  ../src/shminterop/hc/BpHealthConnectSync.java \
  $(find src -name '*.java')

java -Xmx256m -cp "$OUT/classes" shminterop.hc.BpHealthConnectSyncTest
