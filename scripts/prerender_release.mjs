// Writes the latest release into the published page, so that its first paint already names the version.
// Usage: node scripts/prerender_release.mjs <site-dir>   (reads release.json, rewrites index.html)

import { readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import "../site/release.js";

const { RELEASES_URL, parseRelease, downloadLabel, releaseLine } = globalThis.LibreWrist;

const escapeHtml = (text) => text.replace(/[&<>"]/g, (char) => `&#${char.charCodeAt(0)};`);

// The page must change with this script: push/test runs it on the real page, so a missing anchor fails CI.
function replace(html, anchor, replacement) {
  if (!html.includes(anchor)) throw new Error(`index.html has no ${anchor}`);
  return html.replaceAll(anchor, () => replacement);
}

export function prerender(html, json) {
  const release = parseRelease(json);
  const apk = release.apks.default;
  html = replace(html, `data-download href="${RELEASES_URL}"`, `data-download href="${escapeHtml(apk.url)}"`);
  html = replace(html, "<span>Download the APK</span>", `<span>${escapeHtml(downloadLabel(release))}</span>`);
  html = replace(html, 'role="status">Android 12 or newer</p>', `role="status">${escapeHtml(releaseLine(release, apk))}</p>`);
  // "<" is escaped so that no value can close the script element.
  const data = JSON.stringify(json).replaceAll("<", "\\u003c");
  return replace(html, "</body>", `  <script type="application/json" id="release-data">${data}</script>\n</body>`);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const dir = process.argv[2];
  if (!dir) throw new Error("usage: node scripts/prerender_release.mjs <site-dir>");
  const page = join(dir, "index.html");
  const json = JSON.parse(readFileSync(join(dir, "release.json"), "utf8"));
  writeFileSync(page, prerender(readFileSync(page, "utf8"), json));
}
