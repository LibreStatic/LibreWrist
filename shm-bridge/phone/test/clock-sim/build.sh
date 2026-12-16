#!/usr/bin/env bash
# Builds the test-only Clock imitation (test.deskclock.sim) without Gradle:
# javac + d8 + aapt2 + apksigner. Output: $WORK_DIR/clock-sim/clock-sim.apk
# Signed with a throwaway debug keystore generated under $WORK_DIR/clock-sim/ (never in the repo).
# Not staged and never prefixed: the package is fixed on purpose.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
source "$HERE/../../../../scripts/lib/common.sh"
require_tools
command -v keytool >/dev/null || die "keytool not found"

MINSDK=29
TARGETSDK=34
OUTDIR="$WORK_DIR/clock-sim"
B="$OUTDIR/build"
KS="$OUTDIR/debug.p12"
KS_PASS="android"
OUT="$OUTDIR/clock-sim.apk"

mkdir -p "$OUTDIR"
rm -rf "$B"; mkdir -p "$B/classes" "$B/dex"

javac --release 11 -nowarn -encoding UTF-8 -classpath "$PLATFORM_JAR" -d "$B/classes" \
  $(find "$HERE/src" -name '*.java')
(cd "$B/classes" && jar cf "$B/classes.jar" .)
"$BT/d8" --release --lib "$PLATFORM_JAR" --min-api "$MINSDK" --output "$B/dex" "$B/classes.jar"
"$BT/aapt2" link -o "$B/base.apk" -I "$PLATFORM_JAR" \
  --manifest "$HERE/AndroidManifest.xml" \
  --rename-manifest-package "${CLOCK_SIM_PACKAGE:-com.android.deskclock}" \
  --min-sdk-version "$MINSDK" --target-sdk-version "$TARGETSDK"
python3 - "$B/base.apk" "$B/dex/classes.dex" <<'PYEOF'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
PYEOF

if [ ! -f "$KS" ]; then
  keytool -genkeypair -storetype PKCS12 -keystore "$KS" -alias clocksim -keyalg RSA \
    -keysize 2048 -validity 3650 -storepass "$KS_PASS" -dname "CN=Clock Sim debug" \
    >/dev/null 2>&1 || die "could not create $KS"
fi
"$BT/zipalign" -f 4 "$B/base.apk" "$B/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-key-alias clocksim --ks-pass "pass:$KS_PASS" \
  --out "$OUT" "$B/aligned.apk"
echo ">> $OUT"
