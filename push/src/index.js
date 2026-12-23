// Stores the push endpoints of people who want release notifications. It never sends anything:
// push/send.mjs does, from GitHub Actions, so the VAPID private key is not here.
//
//   POST /subscribe      {endpoint}    the page
//   POST /unsubscribe    {endpoint}    the page
//   GET  /subscriptions?after=<id>     sender only (ADMIN_TOKEN)
//   POST /prune          {endpoints}   sender only (ADMIN_TOKEN)

const PAGE_SIZE = 500;
const MAX_ENDPOINT = 2048;

// Only real push services, so that nobody can make the sender call another server.
const PUSH_HOSTS = [
  /^fcm\.googleapis\.com$/,
  /^jmt17\.google\.com$/,
  /^updates\.push\.services\.mozilla\.com$/,
  /^([a-z0-9-]+\.)+push\.apple\.com$/,
  /^([a-z0-9-]+\.)+notify\.windows\.com$/,
];

export function isPushEndpoint(value) {
  if (typeof value !== "string" || value.length > MAX_ENDPOINT || !URL.canParse(value)) return false;
  const url = new URL(value);
  return url.protocol === "https:" && !url.port && !url.username && !url.password
    && PUSH_HOSTS.some((host) => host.test(url.hostname));
}

async function isSender(request, env) {
  if (!env.ADMIN_TOKEN) return false;
  const digest = async (text) => new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)));
  const given = await digest(request.headers.get("Authorization") ?? "");
  const expected = await digest(`Bearer ${env.ADMIN_TOKEN}`);
  return given.reduce((difference, byte, i) => difference | (byte ^ expected[i]), 0) === 0;
}

async function route(request, env) {
  const url = new URL(request.url);
  const name = `${request.method} ${url.pathname}`;

  if (name === "GET /subscriptions" || name === "POST /prune") {
    if (!await isSender(request, env)) return new Response(null, { status: 401 });
    if (request.method === "GET") {
      const after = Number(url.searchParams.get("after")) || 0;
      const { results } = await env.DB
        .prepare("SELECT id, endpoint FROM subscriptions WHERE id > ? ORDER BY id LIMIT ?")
        .bind(after, PAGE_SIZE).all();
      return Response.json(results);
    }
    const { endpoints } = await request.json();
    if (endpoints.length) {
      const remove = env.DB.prepare("DELETE FROM subscriptions WHERE endpoint = ?");
      await env.DB.batch(endpoints.map((endpoint) => remove.bind(endpoint)));
    }
    return new Response(null, { status: 204 });
  }

  if (name !== "POST /subscribe" && name !== "POST /unsubscribe") return new Response(null, { status: 404 });
  const { success } = await env.RATE_LIMIT.limit({ key: request.headers.get("CF-Connecting-IP") ?? "" });
  if (!success) return new Response(null, { status: 429 });
  const body = await request.json().catch(() => null);
  if (!isPushEndpoint(body?.endpoint)) return new Response(null, { status: 400 });
  const sql = url.pathname === "/subscribe"
    ? "INSERT INTO subscriptions (endpoint) VALUES (?) ON CONFLICT DO NOTHING"
    : "DELETE FROM subscriptions WHERE endpoint = ?";
  await env.DB.prepare(sql).bind(body.endpoint).run();
  return new Response(null, { status: 204 });
}

export default {
  async fetch(request, env) {
    const response = request.method === "OPTIONS"
      ? new Response(null, { status: 204 })
      : await route(request, env);
    response.headers.set("Access-Control-Allow-Origin", env.SITE_ORIGIN);
    response.headers.set("Access-Control-Allow-Methods", "POST");
    response.headers.set("Access-Control-Allow-Headers", "Content-Type");
    response.headers.set("Access-Control-Max-Age", "86400");
    return response;
  },
};
