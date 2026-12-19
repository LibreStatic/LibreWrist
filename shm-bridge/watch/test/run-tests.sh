#!/usr/bin/env bash
# Host-side (JVM) tests for the watch bridge and the classes both bridges share: compiles the
# pure-Java classes (no Android: FrameMux, EpochAggregator, HealthOutbox, RestModeTracker, WorkoutSession/Codec/Store,
# shm-bridge/common/src except the Android* classes) together with the tests and runs them with
# loopback sockets standing in for RFCOMM.
# Runs against the sources with the `shminterop` marker (the prefix is irrelevant here).
#   MUX_TEST_VERBOSE=1 shm-bridge/watch/test/run-tests.sh   -> mux log + stack traces
set -euo pipefail
cd "$(dirname "$0")"

# A private directory per run (concurrent runs must not delete each other's classes), removed
# on exit; MUX_TEST_OUT names a directory to keep instead.
if [[ -n "${MUX_TEST_OUT:-}" ]]; then
  OUT="$MUX_TEST_OUT"
  mkdir -p "$OUT"
else
  BASE="${WORK_DIR:-$HOME/.cache/shm-interop}"
  mkdir -p "$BASE"
  OUT="$(mktemp -d "$BASE/bridge-watch-test.XXXXXX")"
  trap 'rm -rf "$OUT"' EXIT
fi
mkdir -p "$OUT/classes"

COMMON=../../common
javac --release 11 -nowarn -encoding UTF-8 -d "$OUT/classes" \
  ../src/shminterop/shmbridge/watch/FrameMux.java \
  ../src/shminterop/shmbridge/watch/EpochAggregator.java \
  ../src/shminterop/shmbridge/watch/SyntheticEpochs.java \
  ../src/shminterop/shmbridge/watch/HealthOutbox.java \
  ../src/shminterop/shmbridge/watch/RestModeTracker.java \
  ../src/shminterop/shmbridge/watch/WorkoutSession.java \
  ../src/shminterop/shmbridge/watch/WorkoutCodec.java \
  ../src/shminterop/shmbridge/watch/WorkoutStore.java \
  $(find "$COMMON/src" -name '*.java' ! -name 'Android*.java') \
  $(find "$COMMON/test/src" src -name '*.java')

FAILED=0
for t in shminterop.shmbridge.watch.FrameMuxTest \
         shminterop.shmbridge.common.LinkPolicyTest \
         shminterop.shmbridge.common.AssociationTest \
         shminterop.shmbridge.common.TlsChannelTest \
         shminterop.shmbridge.common.AlarmWindowTest; do
  java -Xmx512m -Dtest.work="$OUT/keys" -cp "$OUT/classes" "$t" || FAILED=1
done
HEALTH_TEST_TMP="$OUT/tmp" java -Xmx256m -cp "$OUT/classes" shminterop.shmbridge.watch.HealthCoreTest || FAILED=1
HEALTH_TEST_TMP="$OUT/tmp" java -Xmx256m -cp "$OUT/classes" shminterop.shmbridge.watch.WorkoutCoreTest || FAILED=1
exit "$FAILED"
