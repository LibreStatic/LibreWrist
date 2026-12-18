#!/usr/bin/env bash
# Host-side (JVM) tests for the phone bridge's pure-Java logic (operation checks, notification
# ids, the secure session as the phone sees it: TLS server, hello, status; health pipeline:
# EpochCodec, SleepStager, HealthRecords, ShealthMapping; watch link: WatchState, WatchEnvelope,
# WatchDispatcher; the chunked broadcast transport on both sides: WatchChunks and Health+'s Chunks) on top of the shared classes
# (shm-bridge/common/src except the Android* classes). Software P-256 keys from keytool.
# Runs against the sources with the `shminterop` marker (the prefix is irrelevant here).
#   MUX_TEST_VERBOSE=1 shm-bridge/phone/test/run-tests.sh   -> stack traces
set -euo pipefail
cd "$(dirname "$0")"

# A private directory per run (concurrent runs must not delete each other's classes), removed
# on exit; PHONE_TEST_OUT names a directory to keep instead.
if [[ -n "${PHONE_TEST_OUT:-}" ]]; then
  OUT="$PHONE_TEST_OUT"
  mkdir -p "$OUT"
else
  BASE="${WORK_DIR:-$HOME/.cache/shm-interop}"
  mkdir -p "$BASE"
  OUT="$(mktemp -d "$BASE/bridge-phone-test.XXXXXX")"
  trap 'rm -rf "$OUT"' EXIT
fi
mkdir -p "$OUT/classes"

COMMON=../../common
javac --release 11 -nowarn -encoding UTF-8 -d "$OUT/classes" \
  ../src/shminterop/shmbridge/phone/PhoneGate.java \
  ../src/shminterop/shmbridge/phone/Epoch.java \
  ../src/shminterop/shmbridge/phone/EpochCodec.java \
  ../src/shminterop/shmbridge/phone/SleepStager.java \
  ../src/shminterop/shmbridge/phone/HealthRecord.java \
  ../src/shminterop/shmbridge/phone/HealthRecords.java \
  ../src/shminterop/shmbridge/phone/HealthForwarder.java \
  ../src/shminterop/shmbridge/phone/ShealthMapping.java \
  ../src/shminterop/shmbridge/phone/WatchJson.java \
  ../src/shminterop/shmbridge/phone/WatchEnvelope.java \
  ../src/shminterop/shmbridge/phone/WatchMessageHandler.java \
  ../src/shminterop/shmbridge/phone/WatchReplier.java \
  ../src/shminterop/shmbridge/phone/WatchDispatcher.java \
  ../src/shminterop/shmbridge/phone/RunningCoachHandler.java \
  ../src/shminterop/shmbridge/phone/WatchSyncHandler.java \
  ../src/shminterop/shmbridge/phone/WatchState.java \
  ../src/shminterop/shmbridge/phone/WatchChunks.java \
  ../../shealth-link/src/shminterop/shmbridge/shealth/Chunks.java \
  ../../watch/src/shminterop/shmbridge/watch/EpochAggregator.java \
  ../../watch/src/shminterop/shmbridge/watch/SyntheticEpochs.java \
  $(find "$COMMON/src" -name '*.java' ! -name 'Android*.java') \
  "$COMMON/test/src/shminterop/shmbridge/common/TestKit.java" \
  "$COMMON/test/src/shminterop/shmbridge/common/TestKeys.java" \
  $(find src -name '*.java')

FAILED=0
for t in shminterop.shmbridge.phone.PhoneGateTest \
         shminterop.shmbridge.phone.PhoneSessionTest; do
  java -Xmx512m -Dtest.work="$OUT/keys" -cp "$OUT/classes" "$t" || FAILED=1
done
java -Xmx256m -cp "$OUT/classes" shminterop.shmbridge.phone.HealthTest || FAILED=1
java -Xmx256m -cp "$OUT/classes" shminterop.shmbridge.phone.WatchLinkTest || FAILED=1
java -Xmx256m -cp "$OUT/classes" shminterop.shmbridge.phone.ChunksTest || FAILED=1
exit "$FAILED"
