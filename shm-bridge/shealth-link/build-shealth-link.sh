#!/usr/bin/env bash
# Compile the Samsung Health+ link (shm-bridge/shealth-link/src) to smali for injection.
#
#   shm-bridge/shealth-link/build-shealth-link.sh [out_smali_dir]
#
# The Samsung Health SDK classes it calls ship inside the app; stubs/ holds compile-only
# signatures that never reach the dex.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/../../scripts/lib/common.sh"
require_tools

OUT="${1:-$WORK_DIR/shealth-link/smali}"
T="$WORK_DIR/shealth-link/build"
D="$SHM_ROOT/shm-bridge/shealth-link"
rm -rf "$T"; mkdir -p "$T/classes" "$T/stub-classes" "$T/dex"

python3 "$SHM_ROOT/scripts/lib/stage_prefix.py" "$D/src" "$T/src" >/dev/null

javac -nowarn --release 11 -classpath "$PLATFORM_JAR" -d "$T/stub-classes" \
  $(find "$D/stubs" -name '*.java')

javac -nowarn --release 11 -classpath "$PLATFORM_JAR:$T/stub-classes" \
  -d "$T/classes" $(find "$T/src" -name '*.java')
[ -n "$(find "$T/classes" -name '*.class' | head -1)" ] || die "javac produced no classes"

(cd "$T/classes" && jar cf "$T/classes.jar" "${PKG_PATH%%/*}")
"$BT/d8" --release --min-api 29 --lib "$PLATFORM_JAR" --classpath "$T/stub-classes" --output "$T/dex" "$T/classes.jar"

(cd "$T/dex" && zip -q "$T/dex.zip" classes.dex)
apktool d -f -r "$T/dex.zip" -o "$T/smali-out" >/dev/null
rm -rf "$OUT"; mkdir -p "$OUT"
cp -r "$T/smali-out/smali/." "$OUT/"
rm -rf "$T"
echo "OK: shealth-link smali in $OUT"
