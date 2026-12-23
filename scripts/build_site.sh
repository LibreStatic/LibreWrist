#!/usr/bin/env bash
# Assembles the landing page (site/) and the media it borrows from docs/ into one directory.
# Usage: scripts/build_site.sh <output-dir>
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
out="${1:?usage: scripts/build_site.sh <output-dir>}"
mkdir -p "$out/walkthrough"
cp -R "$root/site/." "$out/"
cp "$root/docs/media/quick-start.mp4" "$out/"
for shot in 05-watch-adb-pairing 09-official-apps 12-building 19-self-test; do
  cp "$root/docs/images/walkthrough/$shot.png" "$out/walkthrough/"
done
