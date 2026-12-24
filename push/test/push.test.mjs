import assert from "node:assert/strict";
import { createPublicKey, generateKeyPairSync, verify } from "node:crypto";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import { afterEach, test } from "node:test";
import worker, { isPushEndpoint } from "../src/index.js";
import { sendAll, vapidHeader } from "../send.mjs";
import { prerender } from "../../scripts/prerender_release.mjs";
import "../../site/release.js";

const API = "https://push.test";
const FCM = "https://fcm.googleapis.com/fcm/send/";
const { privateKey: { d }, publicKey } = (() => {
  const jwk = generateKeyPairSync("ec", { namedCurve: "P-256" }).privateKey.export({ format: "jwk" });
  const point = Buffer.concat([Buffer.from([4]), Buffer.from(jwk.x, "base64url"), Buffer.from(jwk.y, "base64url")]);
  return { privateKey: jwk, publicKey: point.toString("base64url") };
})();

const realFetch = globalThis.fetch;
afterEach(() => { globalThis.fetch = realFetch; });

// The part of the D1 API the worker uses, over an in-memory SQLite.
function environment({ allowed = true } = {}) {
  const db = new DatabaseSync(":memory:");
  db.exec(readFileSync(new URL("../schema.sql", import.meta.url), "utf8"));
  const prepare = (sql) => ({
    bind: (...values) => ({
      run: async () => db.prepare(sql).run(...values),
      all: async () => ({ results: db.prepare(sql).all(...values) }),
    }),
  });
  return {
    db,
    SITE_ORIGIN: "https://librewrist.librestatic.com",
    ADMIN_TOKEN: "secret",
    RATE_LIMIT: { limit: async () => ({ success: allowed }) },
    DB: { prepare, batch: (statements) => Promise.all(statements.map((statement) => statement.run())) },
  };
}

const post = (env, path, body, headers = {}) =>
  worker.fetch(new Request(API + path, { method: "POST", body: JSON.stringify(body), headers }), env);
const stored = (env) => env.db.prepare("SELECT endpoint FROM subscriptions ORDER BY id").all().map((row) => row.endpoint);

test("only push services are accepted as endpoints", () => {
  assert.ok(isPushEndpoint(FCM + "abc"));
  assert.ok(isPushEndpoint("https://updates.push.services.mozilla.com/wpush/v2/abc"));
  assert.ok(isPushEndpoint("https://web.push.apple.com/abc"));
  assert.ok(isPushEndpoint("https://wns2-by3p.notify.windows.com/w/?token=abc"));
  for (const bad of [
    "http://fcm.googleapis.com/x", "https://fcm.googleapis.com.evil.test/x", "https://evil.test/fcm.googleapis.com",
    "https://fcm.googleapis.com:8443/x", "https://user@fcm.googleapis.com/x", "nope", null, 5, FCM + "a".repeat(2048),
  ]) assert.equal(isPushEndpoint(bad), false, String(bad));
});

test("subscribing twice stores one row and unsubscribing deletes it", async () => {
  const env = environment();
  const response = await post(env, "/subscribe", { endpoint: FCM + "a" });
  assert.equal(response.status, 204);
  assert.equal(response.headers.get("Access-Control-Allow-Origin"), env.SITE_ORIGIN);
  await post(env, "/subscribe", { endpoint: FCM + "a" });
  assert.deepEqual(stored(env), [FCM + "a"]);
  await post(env, "/unsubscribe", { endpoint: FCM + "a" });
  assert.deepEqual(stored(env), []);
});

test("bad input, rate limits and unknown routes are refused", async () => {
  assert.equal((await post(environment(), "/subscribe", { endpoint: "https://evil.test/" })).status, 400);
  assert.equal((await post(environment(), "/subscribe", null)).status, 400);
  assert.equal((await post(environment({ allowed: false }), "/subscribe", { endpoint: FCM + "a" })).status, 429);
  assert.equal((await post(environment(), "/other", {})).status, 404);
});

test("the subscriber list needs the admin token", async () => {
  const env = environment();
  const list = (headers) => worker.fetch(new Request(API + "/subscriptions", { headers }), env);
  assert.equal((await list({})).status, 401);
  assert.equal((await list({ Authorization: "Bearer wrong" })).status, 401);
  assert.equal((await list({ Authorization: "Bearer secret" })).status, 200);
  assert.equal((await post(env, "/prune", { endpoints: [] })).status, 401);
  assert.equal((await worker.fetch(new Request(API + "/subscriptions", { headers: { Authorization: "Bearer undefined" } }),
    { ...env, ADMIN_TOKEN: undefined })).status, 401);
});

test("the VAPID header is a valid ES256 token for the push service", () => {
  const now = 1_800_000_000_000;
  const [, token, key] = /^vapid t=([^,]+), k=(.+)$/.exec(vapidHeader(FCM + "a", publicKey, d, now));
  assert.equal(key, publicKey);
  const [header, claims, signature] = token.split(".");
  const { aud, exp } = JSON.parse(Buffer.from(claims, "base64url"));
  assert.equal(aud, "https://fcm.googleapis.com");
  assert.ok(exp > now / 1000 && exp <= now / 1000 + 24 * 3600);
  const point = Buffer.from(publicKey, "base64url");
  const verifier = createPublicKey({ format: "jwk", key: {
    kty: "EC", crv: "P-256", x: point.subarray(1, 33).toString("base64url"), y: point.subarray(33).toString("base64url"),
  } });
  assert.ok(verify("sha256", Buffer.from(`${header}.${claims}`), { key: verifier, dsaEncoding: "ieee-p1363" },
    Buffer.from(signature, "base64url")));
});

test("sending reaches every page, retries, and prunes browsers that are gone", async () => {
  const env = environment();
  for (let i = 0; i < 1100; i++) await env.DB.prepare("INSERT INTO subscriptions (endpoint) VALUES (?)").bind(FCM + i).run();
  const calls = new Map();
  globalThis.fetch = async (url, init) => {
    if (String(url).startsWith(API)) return worker.fetch(new Request(url, init), env);
    const id = String(url).slice(FCM.length);
    calls.set(id, (calls.get(id) ?? 0) + 1);
    if (id === "7" || id === "900") return new Response(null, { status: 410 });
    if (id === "8" && calls.get(id) === 1) return new Response(null, { status: 503 });
    if (id === "9") return new Response(null, { status: 403 });
    return new Response(null, { status: 201 });
  };
  const counts = await sendAll({ api: API, publicKey, privateKey: d, adminToken: "secret", wait: async () => {} });
  assert.deepEqual(counts, { sent: 1097, gone: 2, "failed:403": 1 });
  assert.equal(calls.size, 1100);
  assert.equal(calls.get("8"), 2);
  assert.equal(calls.get("9"), 1);
  assert.equal(stored(env).length, 1098);
});

test("a subscription refused once is retried a minute later and kept", async () => {
  const env = environment();
  await env.DB.prepare("INSERT INTO subscriptions (endpoint) VALUES (?)").bind(FCM + "new").run();
  let clock = 0;
  globalThis.fetch = async (url, init) => {
    if (String(url).startsWith(API)) return worker.fetch(new Request(url, init), env);
    return new Response(null, { status: clock < 30_000 ? 410 : 201 });
  };
  const counts = await sendAll({ api: API, publicKey, privateKey: d, adminToken: "secret", wait: async (ms) => { clock += ms; } });
  assert.deepEqual(counts, { sent: 1 });
  assert.equal(stored(env).length, 1);
});

test("the release comes from the page, and from GitHub only when that fails", async () => {
  const url = "https://github.com/LibreStatic/LibreWrist/releases/download/patcher-v1.0.0-r1/openshm-patcher-1.0.0-r1.apk";
  const json = { published_at: "2026-01-01T00:00:00Z", assets: [{ name: "openshm-patcher-1.0.0-r1.apk", browser_download_url: url, size: 5 }] };
  let asked = [];
  let pageStatus = 200;
  globalThis.fetch = async (address) => {
    asked.push(address);
    return address === "release.json" && pageStatus !== 200 ? new Response(null, { status: pageStatus }) : Response.json(json);
  };
  assert.equal((await LibreWrist.fetchLatest()).version, "1.0.0");
  assert.deepEqual(asked, ["release.json"]);
  asked = [];
  pageStatus = 404;
  assert.equal((await LibreWrist.fetchLatest()).version, "1.0.0");
  assert.deepEqual(asked, ["release.json", "https://api.github.com/repos/LibreStatic/LibreWrist/releases/latest"]);
});

test("the published page names the release before any script runs", () => {
  const url = "https://github.com/LibreStatic/LibreWrist/releases/download/patcher-v1.0.0-r1/openshm-patcher-1.0.0-r1.apk";
  const json = {
    tag_name: "</script>",
    published_at: "2026-01-01T23:30:00Z",
    assets: [{ name: "openshm-patcher-1.0.0-r1.apk", browser_download_url: url, size: 39_400_000 }],
  };
  const page = readFileSync(new URL("../../site/index.html", import.meta.url), "utf8");
  const html = prerender(page, json);
  assert.ok(html.includes("<span>Download 1.0.0</span>"));
  // A cached page must not offer an old APK.
  assert.ok(!html.includes(`href="${url}"`));
  assert.ok(!html.includes("Download the APK"));
  assert.ok(html.includes(">Released January 1, 2026, 39 MB, Android 12 or newer</p>"));
  const [, data] = /<script type="application\/json" id="release-data">(.*?)<\/script>/.exec(html);
  assert.deepEqual(JSON.parse(data), json);
  assert.throws(() => prerender("<body></body>", json));
});

test("release assets are matched to the right build", () => {
  const base = "https://github.com/LibreStatic/LibreWrist/releases/download/patcher-v1.2.3-beta-r9/";
  const asset = (name) => ({ name, browser_download_url: base + name, size: 5, digest: "sha256:ab" });
  const assets = ["openshm-patcher-guide-1.2.3-beta-r9.apk", "openshm-patcher-noguide-1.2.3-beta-r9.apk",
    "openshm-patcher-1.2.3-beta-r9.apk", "SHA256SUMS"].map(asset);
  const release = LibreWrist.parseRelease({ published_at: "2026-01-01T00:00:00Z", assets });
  assert.equal(release.version, "1.2.3-beta");
  assert.equal(release.build, 9);
  assert.equal(release.apks.default.name, "openshm-patcher-1.2.3-beta-r9.apk");
  assert.equal(release.apks.guide.name, "openshm-patcher-guide-1.2.3-beta-r9.apk");
  assert.equal(release.apks.noguide.name, "openshm-patcher-noguide-1.2.3-beta-r9.apk");
  assert.throws(() => LibreWrist.parseRelease({ assets: [] }));
  assert.throws(() => LibreWrist.parseRelease({ assets: [{ ...assets[2], browser_download_url: "https://evil.test/a.apk" }] }));
});
