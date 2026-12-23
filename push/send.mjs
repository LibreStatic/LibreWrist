// Tells every subscribed browser that a release is out. Run by .github/workflows/release-push.yml.
// The pushes carry no payload; the service worker (site/sw.js) reads the release from GitHub.
//
// Environment: PUSH_ADMIN_TOKEN, VAPID_PRIVATE_KEY. The server address and the public key come from
// site/config.js. Endpoints are private and Actions logs are public: only counts are printed.
import { createPrivateKey, sign } from "node:crypto";
import { fileURLToPath } from "node:url";
import "../site/config.js";

const SITE = "https://librewrist.librestatic.com/";
const CONCURRENCY = 40;
const TTL_SECONDS = 7 * 24 * 3600;
const ATTEMPTS = 3;
const PRUNE_SIZE = 500; // as many as the worker lists at a time
// FCM can answer 410 for a subscription made seconds ago, then accept it.
const GONE_RECHECK_MS = 60_000;

const base64url = (data) => Buffer.from(data).toString("base64url");

export function vapidHeader(endpoint, publicKey, privateKey, now = Date.now()) {
  const point = Buffer.from(publicKey, "base64url");
  const key = createPrivateKey({
    format: "jwk",
    key: {
      kty: "EC", crv: "P-256", d: privateKey,
      x: base64url(point.subarray(1, 33)), y: base64url(point.subarray(33)),
    },
  });
  const claims = { aud: new URL(endpoint).origin, exp: Math.floor(now / 1000) + 12 * 3600, sub: SITE };
  const token = `${base64url('{"typ":"JWT","alg":"ES256"}')}.${base64url(JSON.stringify(claims))}`;
  const signature = sign("sha256", Buffer.from(token), { key, dsaEncoding: "ieee-p1363" });
  return `vapid t=${token}.${base64url(signature)}, k=${publicKey}`;
}

// Returns "sent", "gone" (the browser unsubscribed) or "failed:<reason>".
async function push(endpoint, authorization, wait) {
  let reason;
  for (let attempt = 1; attempt <= ATTEMPTS; attempt++) {
    let delay = 2 ** attempt;
    try {
      const response = await fetch(endpoint, {
        method: "POST",
        headers: { Authorization: authorization, TTL: String(TTL_SECONDS), Topic: "release", Urgency: "normal" },
        redirect: "error",
        signal: AbortSignal.timeout(15_000),
      });
      await response.body?.cancel();
      if (response.ok) return "sent";
      if (response.status === 404 || response.status === 410) return "gone";
      reason = `failed:${response.status}`;
      if (response.status !== 429 && response.status < 500) return reason;
      delay = Math.min(Number(response.headers.get("Retry-After")) || delay, 60);
    } catch {
      reason = "failed:network";
    }
    if (attempt < ATTEMPTS) await wait(delay * 1000);
  }
  return reason;
}

export async function sendAll({ api, publicKey, privateKey, adminToken, wait = (ms) => new Promise((done) => setTimeout(done, ms)) }) {
  const server = async (path, init = {}) => {
    const response = await fetch(api + path, {
      ...init,
      headers: { Authorization: `Bearer ${adminToken}`, "Content-Type": "application/json" },
    });
    if (!response.ok) throw new Error(`${path.split("?")[0]} answered ${response.status}`);
    return response;
  };

  const counts = {};
  const headers = new Map();
  const headerFor = (endpoint) => {
    const { origin } = new URL(endpoint);
    if (!headers.has(origin)) headers.set(origin, vapidHeader(endpoint, publicKey, privateKey));
    return headers.get(origin);
  };

  // Counts every result except "gone", and returns the endpoints that gave it.
  const pushAll = async (endpoints) => {
    const queue = [...endpoints];
    const gone = [];
    await Promise.all(Array.from({ length: CONCURRENCY }, async () => {
      for (let endpoint = queue.pop(); endpoint; endpoint = queue.pop()) {
        const result = await push(endpoint, headerFor(endpoint), wait);
        if (result === "gone") gone.push(endpoint);
        else counts[result] = (counts[result] ?? 0) + 1;
      }
    }));
    return gone;
  };

  const suspects = [];
  for (let after = 0; ;) {
    const page = await (await server(`/subscriptions?after=${after}`)).json();
    if (!page.length) break;
    after = page.at(-1).id;
    suspects.push(...await pushAll(page.map((row) => row.endpoint)));
  }
  if (!suspects.length) return counts;

  // Only a second refusal deletes a subscriber: the browser would never know, and never hear again.
  await wait(GONE_RECHECK_MS);
  const gone = await pushAll(suspects);
  if (gone.length) counts.gone = gone.length;
  for (let i = 0; i < gone.length; i += PRUNE_SIZE) {
    await server("/prune", { method: "POST", body: JSON.stringify({ endpoints: gone.slice(i, i + PRUNE_SIZE) }) });
  }
  return counts;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const { api, vapidPublicKey } = globalThis.LIBREWRIST_PUSH;
  const { PUSH_ADMIN_TOKEN, VAPID_PRIVATE_KEY } = process.env;
  if (!api || !vapidPublicKey) {
    console.log("Push is not configured in site/config.js; nothing to send.");
  } else if (!PUSH_ADMIN_TOKEN || !VAPID_PRIVATE_KEY) {
    console.error("::error::the PUSH_ADMIN_TOKEN and VAPID_PRIVATE_KEY secrets are required");
    process.exitCode = 1;
  } else {
    const counts = await sendAll({ api, publicKey: vapidPublicKey, privateKey: VAPID_PRIVATE_KEY, adminToken: PUSH_ADMIN_TOKEN });
    console.log("Result:", counts);
    if (Object.keys(counts).some((result) => result.startsWith("failed"))) {
      console.log("::warning::some notifications could not be delivered");
      // Nothing got through: a wrong key or a broken sender, not a few unreachable browsers.
      if (!counts.sent) process.exitCode = 1;
    }
  }
}
