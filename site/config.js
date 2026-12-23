// Push settings, read by the page, the service worker and push/send.mjs. Both values are public.
// While either is empty the page hides its notification controls. Setup: push/README.md.
globalThis.LIBREWRIST_PUSH = {
  api: "https://librewrist-push.librestatic.com",
  vapidPublicKey: "",
};
