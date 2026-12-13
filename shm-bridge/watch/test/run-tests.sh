#!/usr/bin/env bash
# Host-side (JVM) tests for the watch bridge and the classes both bridges share: compiles the
# pure-Java classes (no Android: FrameMux, shm-bridge/common/src except the Android* classes)
# together with the tests and runs them with loopback sockets standing in for RFCOMM.
# Runs against the sources with the `shminterop` marker (the prefix is irrelevant here).
#   MUX_TEST_VERBOSE=1 shm-bridge/watch/test/run-tests.sh   -> mux log + stack traces
set -euo pipefail
cd "$(dirname "$0")"

OUT="${MUX_TEST_OUT:-${WORK_DIR:-$HOME/.cache/shm-interop}/bridge-watch-test}"
rm -rf "$OUT"
mkdir -p "$OUT/classes"

COMMON=../../common
javac --release 11 -nowarn -encoding UTF-8 -d "$OUT/classes" \
  ../src/shminterop/shmbridge/watch/FrameMux.java \
  $(find "$COMMON/src" -name '*.java' ! -name 'Android*.java') \
  $(find "$COMMON/test/src" src -name '*.java')

FAILED=0
for t in shminterop.shmbridge.watch.FrameMuxTest \
         shminterop.shmbridge.common.LinkPolicyTest \
         shminterop.shmbridge.common.AssociationTest \
         shminterop.shmbridge.common.TlsChannelTest; do
  java -Xmx512m -Dtest.work="$OUT/keys" -cp "$OUT/classes" "$t" || FAILED=1
done
exit "$FAILED"
