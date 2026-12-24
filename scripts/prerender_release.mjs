// Writes the latest release into the published page, so that its first paint already names the version.
// The links stay on GitHub's latest release, because a cached page can be older than that release.
// Usage: node scripts/prerender_release.mjs <site-dir>   (reads release.json, rewrites index.html)

import { readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import "../site/release.js";

const { parseRelease, downloadLabel, releaseLine } = globalThis.LibreWrist;

const escapeHtml = (text) => text.replace(/[&<>"]/g, (char) => `&#${char.charCodeAt(0)};`);

// The page must change with this script: push/test runs it on the real page, so a missing anchor fails CI.
function replace(html, anchor, replacement) {
  if (!html.includes(anchor)) throw new Error(`index.html has no ${anchor}`);
  return html.replaceAll(anchor, () => replacement);
}

export function prerender(html, json) {
  const release = parseRelease(json);
  const apk = release.apks.default;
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
  const html = prerender(readFileSync(page, "utf8"), json);
  // The workflow publishes the original page if this fails, so never leave a half-written one.
  const partial = `${page}.partial`;
  try {
    writeFileSync(partial, html);
    renameSync(partial, page);
  } finally {
    rmSync(partial, { force: true });
  }
}
