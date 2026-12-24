const $ = (id) => document.getElementById(id);

// Storage can be blocked; the page then works without remembering anything.
const store = {
  get(key) {
    try { return JSON.parse(localStorage.getItem(`librewrist.${key}`)); } catch { return null; }
  },
  set(key, value) {
    try { localStorage.setItem(`librewrist.${key}`, JSON.stringify(value)); } catch { /* not remembered */ }
  },
};

const downloadLinks = [...document.querySelectorAll("[data-download]")];
const variantInputs = [...document.querySelectorAll('input[name="variant"]')];
// The release that the deployment wrote into the page (scripts/prerender_release.mjs), if any. It is only
// for display: the page can come from the cache, so downloads wait for `release`, read from the network.
let snapshot = $("release-data") && LibreWrist.parseRelease(JSON.parse($("release-data").textContent));
let release = null;

const selectedInput = () => variantInputs.find((input) => input.checked);
const selectedVariant = () => selectedInput().value;
const selectedApk = () => release?.apks[selectedVariant()];

function render() {
  const shown = release ?? snapshot;
  const apk = shown?.apks[selectedVariant()];
  const offered = selectedApk();
  // A new deployment can run with an older cached release.js that lacks the wording; the plain texts then stay.
  const label = (apk && LibreWrist.downloadLabel?.(shown)) ?? "Download the APK";
  for (const link of downloadLinks) {
    link.href = offered?.url ?? LibreWrist.RELEASES_URL;
    link.querySelector("span").textContent = label;
  }
  $("choose-label").textContent = selectedVariant() === "default"
    ? "Choose another build"
    : `Build: ${selectedInput().closest("label").querySelector("b").textContent}`;
  // The checksum belongs to the file that the links download, not to the snapshot.
  $("hash-row").hidden = !offered?.sha256;
  $("hash").textContent = offered?.sha256 ?? "";
  if (!apk) {
    $("release-line").textContent = "Android 12 or newer. The button opens the latest release on GitHub.";
    return;
  }
  const last = store.get(`downloaded.${selectedVariant()}`);
  // One note at a time: a longer line would wrap and push the page down after a download.
  const note = !last ? undefined : last.build === shown.build ? "already downloaded" : `you had ${last.version}`;
  $("release-line").textContent = LibreWrist.releaseLine?.(shown, apk, note) ?? "Android 12 or newer";
}

let toastTimer;
function toast(message) {
  // An open dialog makes the rest of the page inert, this message included.
  $("builds").close();
  $("toast-text").textContent = message;
  $("toast").classList.add("open");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(closeToast, 15_000);
}
function closeToast() {
  $("toast").classList.remove("open");
}

function noteDownload() {
  dispatchEvent(new Event("backdrop-burst"));
  if (!selectedApk()) return;
  store.set(`downloaded.${selectedVariant()}`, { version: release.version, build: release.build });
  toast(`Downloading ${release.version}. Open the file when it finishes. If Android asks, allow your browser to install apps.`);
  render();
}

async function loadRelease() {
  // A notification tap opens ?download=1. Drop it first so that a reload does not download again.
  const autoDownload = new URLSearchParams(location.search).has("download");
  if (autoDownload) history.replaceState(null, "", location.pathname);
  if (snapshot) render();
  try {
    release = await LibreWrist.fetchLatest();
  } catch (error) {
    console.warn("Could not read the latest release", error);
    // The button now opens GitHub's latest release, which can be newer than the snapshot: stop naming a version.
    snapshot = null;
    render();
    if (autoDownload) toast("The download could not start by itself. Use the button to get the new version.");
    return;
  }
  render();
  if (autoDownload) {
    const { url } = selectedApk() ?? { url: LibreWrist.RELEASES_URL };
    noteDownload();
    location.href = url;
  }
}

function setUpVariants() {
  const saved = variantInputs.find((input) => input.value === store.get("variant"));
  if (saved) saved.checked = true;
  for (const input of variantInputs) {
    input.addEventListener("change", () => {
      store.set("variant", input.value);
      render();
    });
  }
  const dialog = $("builds");
  $("choose").addEventListener("click", () => {
    dialog.showModal();
    selectedInput().focus();
  });
  // The form fills the dialog, so a click on the dialog itself landed outside, on the backdrop.
  dialog.addEventListener("click", (event) => { if (event.target === dialog) dialog.close(); });
}

function setUpInstall() {
  if (matchMedia("(display-mode: standalone)").matches) {
    $("install-card").hidden = true;
    return;
  }
  let prompt = null;
  addEventListener("beforeinstallprompt", (event) => {
    event.preventDefault();
    prompt = event;
    $("install").hidden = false;
    $("install-text").textContent = "It opens like an app, but it is only this page.";
  });
  addEventListener("appinstalled", () => {
    $("install").hidden = true;
    $("install-text").textContent = "Done. LibreWrist is on your home screen.";
  });
  $("install").addEventListener("click", async () => {
    $("install").disabled = true;
    await prompt.prompt();
    await prompt.userChoice;
    // A prompt works once; the browser sends another event if the page can still be installed.
    $("install").hidden = true;
    $("install").disabled = false;
    $("install-text").textContent = "You can also add it from the browser's ⋮ menu.";
  });
}

async function setUpPush(registration) {
  const { api, vapidPublicKey } = LIBREWRIST_PUSH;
  if (!api || !vapidPublicKey) return;
  const button = $("push");
  $("push-card").hidden = false;
  if (!registration?.pushManager || !("Notification" in window)) {
    button.hidden = true;
    $("push-text").textContent = "This browser cannot receive notifications from web pages. Chrome and Firefox on Android can.";
    return;
  }

  let subscription = await registration.pushManager.getSubscription();

  function show(message) {
    const blocked = Notification.permission === "denied";
    button.hidden = blocked;
    $("push-label").textContent = subscription ? "Turn off notifications" : "Turn on notifications";
    $("push-text").textContent = message ?? (blocked
      ? "Notifications are blocked for this page. Allow them in the browser's site settings, then reload."
      : subscription
        ? "Notifications are on. Tap one and the new APK downloads."
        : "Tap the notification and the new APK downloads.");
  }

  async function turnOn() {
    if (await Notification.requestPermission() !== "granted") return show();
    try {
      subscription = await LibreWrist.subscribe(registration);
      show();
    } catch (error) {
      console.warn("Could not subscribe", error);
      await (await registration.pushManager.getSubscription())?.unsubscribe();
      show("Notifications could not be turned on. Check your connection and try again.");
    }
  }

  async function turnOff() {
    try {
      await LibreWrist.postEndpoint(`${api}/unsubscribe`, subscription.endpoint);
      await subscription.unsubscribe();
      subscription = null;
      show();
    } catch (error) {
      console.warn("Could not unsubscribe", error);
      show("Notifications could not be turned off. Check your connection and try again.");
    }
  }

  // Store it again on each visit, in case the server lost it. The button waits for this: a late
  // refresh would undo "Turn off".
  if (subscription && Notification.permission === "granted") {
    button.disabled = true;
    show("Checking that notifications still reach this browser…");
    try {
      subscription = await LibreWrist.subscribe(registration);
      show();
    } catch (error) {
      console.warn("Could not refresh the subscription", error);
      show("Notifications are on, but the server did not confirm it, so you may miss a version. Reload the page to try again.");
    }
    button.disabled = false;
  } else {
    show();
  }

  button.addEventListener("click", async () => {
    button.disabled = true;
    await (subscription ? turnOff() : turnOn());
    button.disabled = false;
  });
}

function tick() {
  const now = new Date();
  $("clock").textContent = `${now.getHours()}:${String(now.getMinutes()).padStart(2, "0")}`;
  setTimeout(tick, 60_000 - (now % 60_000));
}

tick();
setUpVariants();
setUpInstall();
for (const link of downloadLinks) {
  link.addEventListener("click", noteDownload);
}
$("toast-close").addEventListener("click", closeToast);
loadRelease();
if ("serviceWorker" in navigator) {
  navigator.serviceWorker.register("sw.js")
    .then(() => navigator.serviceWorker.ready)
    .then(setUpPush)
    .catch((error) => console.warn("Service worker unavailable", error));
} else {
  setUpPush(null);
}
