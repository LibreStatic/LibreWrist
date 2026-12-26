#!/usr/bin/env bash
# Build the patched SHM phone app.
#
#   scripts/build_shm_phone.sh [gms]
#
# phone-mod (the Health Connect hook) compiled to smali + official APK (sha256 verified) ->
# superpatcher (catalogue/catalogue.json, profile gms) injecting it as a new smali_classesN dir ->
# apktool b -> sign -> $DIST_DIR/shm-phone-1.5.3.011-gms.apk
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

PROFILE="${1:-gms}"
[ "$PROFILE" = gms ] || die "unknown profile: $PROFILE (only gms; the PC relay variant was dropped)"
require_tools

OFFICIAL="$(official_apk shm-phone-1.5.3.011.apk)"
W="$WORK_DIR/build-shm-phone"
rm -rf "$W"; mkdir -p "$W"

MOD_SMALI="$WORK_DIR/phone-mod/smali"
"$SHM_ROOT/phone-mod/build-phone-mod.sh" "$MOD_SMALI"

python3 "$SHM_ROOT/scripts/superpatcher.py" patch "$OFFICIAL" --profile "$PROFILE" \
  -o "$W" --name shm-phone-1.5.3.011-"$PROFILE" \
  --inject phone-mod="$MOD_SMALI"

OUT="$DIST_DIR/shm-phone-1.5.3.011-$PROFILE.apk"
sign_apk "$W/shm-phone-1.5.3.011-$PROFILE-unsigned.apk" "$OUT"
rm -rf "$W"
echo "OK: $OUT"
