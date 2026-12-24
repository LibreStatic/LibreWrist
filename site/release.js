// Finds the latest LibreWrist release. Shared by the page and the service worker.
(() => {
  const REPO = "LibreStatic/LibreWrist";
  const RELEASES_URL = `https://github.com/${REPO}/releases/latest`;
  const DOWNLOAD_PREFIX = `https://github.com/${REPO}/releases/download/`;
  const VARIANTS = {
    default: /^openshm-patcher-(\d[\w.-]*)-r(\d+)\.apk$/,
    noguide: /^openshm-patcher-noguide-(\d[\w.-]*)-r(\d+)\.apk$/,
    guide: /^openshm-patcher-guide-(\d[\w.-]*)-r(\d+)\.apk$/,
  };

  function parseRelease(json) {
    const release = { version: "", build: 0, publishedAt: json.published_at, apks: {} };
    for (const [variant, pattern] of Object.entries(VARIANTS)) {
      for (const asset of json.assets ?? []) {
        const match = pattern.exec(asset.name);
        if (!match || !asset.browser_download_url.startsWith(DOWNLOAD_PREFIX)) continue;
        release.apks[variant] = {
          name: asset.name,
          url: asset.browser_download_url,
          size: asset.size,
          sha256: (asset.digest ?? "").replace(/^sha256:/, ""),
        };
        if (variant === "default") {
          release.version = match[1];
          release.build = Number(match[2]);
        }
      }
    }
    if (!release.apks.default) throw new Error("The latest release has no patcher APK");
    return release;
  }

  // The wording is shared with scripts/prerender_release.mjs: when the page's script writes these texts
  // again, nothing changes on screen.
  const downloadLabel = (release) => `Download ${release.version}`;

  function releaseLine(release, apk, note = "Android 12 or newer") {
    // In UTC, because the deployment cannot know the visitor's time zone.
    const date = new Date(release.publishedAt)
      .toLocaleDateString("en", { day: "numeric", month: "long", year: "numeric", timeZone: "UTC" });
    return `Released ${date}, ${Math.round(apk.size / 1e6)} MB, ${note}`;
  }

  async function fetchRelease(url) {
    const response = await fetch(url, { cache: "no-store", signal: AbortSignal.timeout(10_000) });
    if (!response.ok) throw new Error(`${url} answered ${response.status}`);
    return parseRelease(await response.json());
  }

  // Each deployment publishes the release next to the page. GitHub's API is only the fallback: it
  // allows 60 requests an hour per address, which people behind one mobile network share.
  async function fetchLatest() {
    try {
      return await fetchRelease("release.json");
    } catch (error) {
      console.warn("Could not read the page's copy of the release", error);
      return fetchRelease(`https://api.github.com/repos/${REPO}/releases/latest`);
    }
  }

  // Creates the push subscription (or returns the existing one) and stores it on the server.
  async function subscribe(registration) {
    const { api, vapidPublicKey } = globalThis.LIBREWRIST_PUSH;
    const subscription = await registration.pushManager.subscribe({
      userVisibleOnly: true,
      applicationServerKey: vapidPublicKey,
    });
    await postEndpoint(`${api}/subscribe`, subscription.endpoint);
    return subscription;
  }

  async function postEndpoint(url, endpoint) {
    const response = await fetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ endpoint }),
      signal: AbortSignal.timeout(10_000),
    });
    if (!response.ok) throw new Error(`The notification server answered ${response.status}`);
  }

  globalThis.LibreWrist = { RELEASES_URL, parseRelease, downloadLabel, releaseLine, fetchLatest, subscribe, postEndpoint };
})();
