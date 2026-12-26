#!/usr/bin/env bash
# Compile phone-mod (BpHealthConnectSync) to smali ready to inject.
#
#   phone-mod/build-phone-mod.sh [OUT_SMALI_DIR]     (default: $WORK_DIR/phone-mod/smali)
#
# Steps: stage_prefix.py (marker `shminterop` -> PKG_PREFIX) -> javac against android.jar
# plus the hand-written stubs in phone-mod/stubs (signatures only, NOT in the dex) -> d8
# -> dex in a zip -> apktool d -> smali.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/../scripts/lib/common.sh"
require_tools

OUT="${1:-$WORK_DIR/phone-mod/smali}"
T="$WORK_DIR/phone-mod/build"
rm -rf "$T"; mkdir -p "$T/classes" "$T/stub-classes" "$T/dex"

python3 "$SHM_ROOT/scripts/lib/stage_prefix.py" "$SHM_ROOT/phone-mod/src" "$T/src" >/dev/null

javac -nowarn --release 8 -classpath "$PLATFORM_JAR" -d "$T/stub-classes" \
  $(find "$SHM_ROOT/phone-mod/stubs" -name '*.java')

javac -nowarn --release 8 -classpath "$PLATFORM_JAR:$T/stub-classes" \
  -d "$T/classes" $(find "$T/src" -name '*.java')
[ -n "$(find "$T/classes" -name '*.class' | head -1)" ] || die "javac produced no classes"

# only our classes go to the dex (the stubs stay out)
(cd "$T/classes" && jar cf "$T/classes.jar" "${PKG_PATH%%/*}")
"$BT/d8" --release --min-api 31 --lib "$PLATFORM_JAR" --classpath "$T/stub-classes" --output "$T/dex" "$T/classes.jar"

(cd "$T/dex" && zip -q "$T/dex.zip" classes.dex)
apktool d -f -r "$T/dex.zip" -o "$T/smali-out" >/dev/null
rm -rf "$OUT"; mkdir -p "$OUT"
cp -r "$T/smali-out/smali/." "$OUT/"
rm -rf "$T"
echo "OK: phone-mod smali in $OUT"
