importScripts("config.js", "release.js");

const CACHE = "librewrist-shell-v1";
const SHELL = [
  "./", "styles.css", "config.js", "release.js", "app.js", "manifest.webmanifest",
  "fonts/google-sans-flex.woff2", "icons/icon.svg",
];

self.addEventListener("install", (event) => {
  event.waitUntil(caches.open(CACHE).then((cache) => cache.addAll(SHELL)).then(() => self.skipWaiting()));
});

self.addEventListener("activate", (event) => {
  event.waitUntil((async () => {
    for (const key of await caches.keys()) {
      if (key.startsWith("librewrist-shell-") && key !== CACHE) await caches.delete(key);
    }
    await self.clients.claim();
  })());
});

// Network first, so a new deployment shows at once; the cache only serves the page offline.
self.addEventListener("fetch", (event) => {
  const { request } = event;
  const url = new URL(request.url);
  if (request.method !== "GET" || url.origin !== location.origin || request.headers.has("range")) return;
  event.respondWith((async () => {
    const cache = await caches.open(CACHE);
    const key = url.origin + url.pathname;
    try {
      const response = await fetch(request);
      if (response.status === 200) event.waitUntil(cache.put(key, response.clone()));
      return response;
    } catch (error) {
      const cached = await cache.match(key);
      if (cached) return cached;
      throw error;
    }
  })());
});

// Pushes carry no data: they only say "look for a release". What the notification shows, and what
// a tap downloads, always comes from GitHub.
self.addEventListener("push", (event) => {
  event.waitUntil((async () => {
    let title = "A new LibreWrist version is out";
    try {
      title = `LibreWrist ${(await LibreWrist.fetchLatest()).version} is out`;
    } catch (error) {
      console.warn("Could not read the latest release", error);
    }
    await self.registration.showNotification(title, {
      body: "Tap to download the APK.",
      icon: "icons/icon-192.png",
      badge: "icons/badge.png",
      tag: "release",
      renotify: true,
    });
  })());
});

self.addEventListener("notificationclick", (event) => {
  event.notification.close();
  event.waitUntil(self.clients.openWindow(new URL("./?download=1", self.registration.scope).href));
});

self.addEventListener("pushsubscriptionchange", (event) => {
  event.waitUntil(LibreWrist.subscribe(self.registration).catch(async (error) => {
    // Background Sync retries once the phone is online. Without it, the next visit to the page does.
    if (!self.registration.sync) throw error;
    await self.registration.sync.register("subscribe");
  }));
});

self.addEventListener("sync", (event) => {
  if (event.tag === "subscribe") event.waitUntil(LibreWrist.subscribe(self.registration));
});
