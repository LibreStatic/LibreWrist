# Privacy and your data

LibreWrist runs on your phone and talks to your own watch. It has no account, no analytics, no crash
reporting and no server of its own. (The optional notifications of the [landing page](#the-landing-page)
do use one.) This page lists what the patcher app stores, every copy of your
signing key, every network connection it makes, what the device logs contain, and what the apps it
builds do on their own.

"The patcher" below is the LibreWrist app (`io.openshm.patcher`). "Derived apps" are the apps it
builds from the official Samsung APKs (SHM, Samsung Health+ and the others), plus our two bridge apps.

## What the patcher stores, and where

| Data | Where | Protection | Leaves the phone? |
|---|---|---|---|
| Signing key | App-private `no_backup` storage | PKCS#12 whose random password is wrapped (AES-256-GCM) by a non-exportable Android Keystore key | Never by itself; only through the copies you choose (see below) |
| Private copy of the key | App-private `no_backup` storage | Same as the key | No |
| ADB identity (to talk to the watch and to this phone) and device records | App-private `no_backup` storage | App-private | No |
| Package prefix and app/patch selection (`setup.xml`) | App preferences | App-private | Yes, with Android's backup and phone-to-phone transfer (see "Android backup") |
| Other settings and consent choices (unattended mode, update checks, self-test results, key backup record) | App preferences | App-private | No |
| Official APKs you imported, built APKs, the downloaded catalogue | App-private files | App-private | No |
| Device logs | App cache (`device-logs/`) | App-private | Only if you export them |
| Guided browser data (cookies and site storage of APKMirror or YingYongBao) | App-private WebView storage | App-private | No |

Nothing is written outside app storage except the key backup files you allow (in
`Documents/OpenSHM`) and the files you save yourself through the system file picker.

### Android backup

The patcher allows Android's backup (`allowBackup`), but its backup rules
(`res/xml/data_extraction_rules.xml`) include **only** `setup.xml`, for both the cloud backup and the
phone-to-phone transfer. A new phone then builds with the same package prefix, which you need
(together with the same key) to keep updating the apps already on the watch. Everything else stays
on the phone: the signing key and its private copy, the ADB keys, consent choices, logs, APKs and
browser data. In particular the key backup record (which key was uploaded where) is not restored on
a new phone or after a reinstall, so LibreWrist never mistakes an old account copy for its own.

The bridge apps set `allowBackup="false"` and hold no secrets.

## Your signing key

Every app LibreWrist builds is signed with one key, created on your phone at the first build.
Android only installs an update over an app signed with the same key. **If the key is lost, the apps
can no longer be updated: they would have to be uninstalled, which deletes their data, and installed
again with a new key.** You also need the same package prefix.

| Copy | Where | Protection | When it is made | How to delete it |
|---|---|---|---|---|
| The key itself | App-private storage, excluded from every backup | Wrapped by a key in this phone's secure hardware (Android Keystore) | First build | Clearing the app's data or uninstalling it (this loses the key) |
| Private copy | App-private storage | As above | After a build, when the password manager is declined or missing | As above. **Signing key → Export file** exports it |
| Backup file + saved password | `Documents/OpenSHM/openshm-signing-key-<digest>-<time>.p12`; the password in your password manager (for example Google Password Manager, which syncs it to your account) | PKCS#12 (PBKDF2-SHA256, AES-256) with a long random password | After a build, only when you accept the system's "save password" prompt | Delete the file in Files and the password in your password manager |
| Backup file with your own password | `Documents/OpenSHM`, or any place you pick | PKCS#12 (AES-256), your password of 12+ characters | Only when you ask (**Signing key → Export a backup**) | Delete the file |
| Google account copy | Google Play services Block Store | End-to-end encrypted by Google when the phone has a screen lock. Without one it stays on this phone (it still moves with a phone-to-phone transfer) | **Only if you allow it** (see below) | **Signing key → Copy in your Google account → off** (asks first, then deletes it). Uninstalling the app does not delete it |

### The Google account copy is opt-in

- After a build, the done screen asks once: **Also keep a copy in your Google account?** *Keep a copy*
  uploads it; *No thanks* only records your answer. Leaving the screen without answering asks again
  after the next build. Nothing is uploaded before you say yes.
- The **Signing key** screen has a switch for it. Turning it on uploads the copy; turning it off asks
  for confirmation and then deletes the copy. When the stored copy holds a *different* key than the
  one on this phone (for example after a reinstall), the confirmation warns that deleting it may
  remove the only copy of that key.
- Declining never deletes anything. Only the explicit delete does.
- Earlier versions uploaded the copy without asking. On an install that already uploaded it, the
  choice starts as "allowed" (nothing changes), and the next done screen and the Signing key screen
  show a one-time notice with **Keep** and a way to delete it.
- A copy that holds another key is never overwritten automatically. It is replaced only when you
  import a key on purpose (and the copy is allowed), or after you delete it.
- If Google Play services does not answer, LibreWrist treats an existing copy as "maybe another key"
  and does not write over it.

### Getting the key back

- **Reinstall on the same phone or a new phone:** before the first build creates a key, LibreWrist
  reads your Google account copy (if there is one) and restores it. Reading your own copy creates no
  new copy and needs no extra consent. If your choice was never asked on this install, it becomes
  "allowed" (the copy already exists and holds this very key), and the next done screen and the
  Signing key screen say once that the key came back from your Google account copy, with **Keep**
  and a way to delete it. This notice does not claim the copy was made without asking: that wording
  is only for copies an earlier version made before the choice existed.
- **If the Google account cannot be checked** (Google Play services is installed but outdated, not
  answering, or the copy cannot be read), the build stops and offers **Try again**, **Import a
  backup** or **Create a new key**. The message itself warns that apps built with another key cannot
  be updated with a new one, so tapping **Create a new key** is the one confirmation; no second
  dialog follows. A new key is never created silently while an
  earlier one might be waiting. Without Google Play services, or when the account answers that it has
  no copy, the first build creates the key as before.
- **From a file:** **Signing key → Import a key** with the backup file and its password (or the saved
  password from your password manager). The screen shows both certificate fingerprints and asks
  before replacing the key.

LibreWrist never regenerates or rotates an existing key, never deletes a backup file, a saved
password or the private copy by itself, and never deletes the Google account copy without your
confirmation.

## Device logs

The **View device logs** link on Welcome and All set opens the device logs screen. Opening it
records nothing.

- Recording starts only when you tap **Start recording**. It runs for 30 minutes; **+30 min** adds
  time, up to 4 hours in total. The screen and an ongoing notification show the time left, and
  **Stop** (in either place) ends it at once.
- It reads, over Wireless debugging, what the patched apps log on your watch and on this phone, plus
  the system lines that name them. The files stay in the app's cache. When a recording stops, a
  one-shot background job (Android JobScheduler, kept across reboots) is scheduled for 24 hours later
  and deletes them even if LibreWrist is not opened again. Android may run it somewhat later than
  that (for example in Doze), and the same check also runs at app start and when the screen opens.
  **Delete logs** removes them at once.
- **Health data is left out by default.** Unless you turn on **Include health data** before
  starting, the night journal of the SpO2 adapter is not read and the health lines our own code writes
  (ECG statistics and heart rate per measurement; SpO2 night windows, events, signal statistics and
  red/IR ratio; blood pressure PPG statistics and the opt-in raw PPG dump (`PpgWire`); the irregular heart rhythm adapter's raw PPG samples
  and window statistics) are dropped before they reach the file. Vendor apps may log health values in their own words, which LibreWrist cannot
  recognise, so check the preview before you share.
- **Export** first shows a review: line counts, a preview of the first and last lines exactly as they
  will be saved, **Hide personal details** (on by default) and, when the recording kept health data,
  **Include health data**. Hiding personal details replaces your package prefix, IP and MAC
  addresses, certificate fingerprints, serial numbers, e-mail addresses, codes and PINs,
  notification titles and texts, Bluetooth device names in the bridge's link and status lines
  (they often contain your name), and long tokens. The device model and Android version stay. The file
  is saved only where you choose, through the system file picker.

The self-test **Share report** shows the report first, with **Hide package prefix** on by default,
and sends it only to the app you pick in the system share sheet.

The self-test also reads Google Play services' Wear Data Layer status (`dumpsys` of its wearable
service) from your watch and, over this phone's own Wireless debugging, from this phone, only to
check that this phone sees the watch app's Wear capabilities and has received what lets watch settings from Galaxy
Wearable reach the watch. It names other apps, so it is read in
memory, never logged, stored or put in the report, and it only connects when this phone's Wireless
debugging connects by itself (it never opens settings or asks for a code). When it cannot connect,
the row offers **Fix**, which opens the pairing step for this phone's Wireless debugging only when
you tap it.

Watch-side diagnostics inside the derived apps (our injected code): the ECG adapter writes signal
statistics to logcat during a measurement, and the SpO2 adapter keeps a short night journal (at most
400 lines) in the app's own external files folder, which only the shell user can read. A test-only
sleep-state driver is inert unless a debug system property is set on the watch.

LibreWrist never sends logs or reports anywhere by itself.

## The interactive guide (guide APK only)

The default APK (`io.openshm.patcher`) and the `noguide` APK declare no accessibility service and
read no other app's screen. Only the opt-in guide APK (`io.openshm.patcher.guide`) declares one, for
Tic's interactive guide:

- It does nothing until you turn it on yourself in Android's accessibility settings. LibreWrist
  explains it first and only opens that settings page for you; it never turns it on.
- Once on, it stays inert unless LibreWrist has just sent you to a setup screen (Settings, a
  permission page, the package installer or Google Play services). Its configuration limits it to
  those apps and LibreWrist itself.
- On those screens it reads the labels and layout to find the row of the current step, reads the
  pairing code from the Wireless debugging dialog to pair, and does the safe taps itself; security
  confirmations, your PIN and anything that deletes data stay with you. Nothing it reads is stored
  or sent anywhere.
- Turn it off at any time in **Settings › Accessibility › Interactive guide**. With **Show Tic's
  tips** off, LibreWrist also stops handing screens to it.

## Network connections of the patcher

Only the patcher app and its ADB library have the internet permission.

| What | Server | When | What is sent | Your control |
|---|---|---|---|---|
| Patch catalogue update | `raw.githubusercontent.com` (this repository's `catalogue/` folder) | Once a day when Home opens, and when you tap **Check for catalogue updates** in the Home menu | An HTTPS request with `User-Agent: LibreWrist/<version>` (no device model, no identifiers). The answer is a signed catalogue, checked before use | **Settings → Check for patch catalogue updates** (on by default) stops the daily check; the manual check still works |
| Patcher update check | `api.github.com` (latest release of the official repository), then the release files (`SHA256SUMS`, the APK) | At start and about every 12 hours in the background; the APK only after you tap **Update** | `User-Agent: LibreWrist/<version>` | **Settings → Check for updates automatically**; local builds without an update repository never check |
| Getting the official APKs | `apkmirror.com`, or `a.app.qq.com` / `sj.qq.com` / `*.dd.qq.com` (China mode) | Only inside the guided browser you open on the "Bring the official apps" step | What any web browser sends to that site (its cookies stay in the app's WebView storage) | You open it; a link outside these sites opens your own browser |
| Google account copy of the key | Google Play services Block Store | Upload: only when allowed. Read: before the first build when no key exists, and on the Signing key screen | The key and its random password, end-to-end encrypted when a screen lock exists | Opt-in, see above |
| Saving the backup password | The system Credential Manager → your password manager | After a build | The backup's name and its random password | The system prompt asks each time |
| Play Store page of Galaxy Wearable | Play Store app or your browser | Only when you tap the link | Handled by that app | You tap it |
| Your watch and this phone | Your own devices on your Wi-Fi (mDNS discovery, Wireless debugging) | Setup, installs, self-test, device logs | ADB commands | You pair each device |

There is no Samsung server traffic from the patcher, no analytics, and no other service.

## Derived apps

- **Bridge apps** (phone and watch): no internet permission. They talk to each other only over
  Bluetooth. They set `allowBackup="false"`.
- **Code we inject into the official apps** (ECG and SpO2 adapters, alarm bridge glue): opens no
  network connections.
- **The official Samsung apps** (SHM, Samsung Health+, Health Platform and the others) keep their own
  network behaviour and backup settings, as described in Samsung's and Google's privacy policies. The
  patches do not change what they send.

## The landing page

<https://librewrist.librestatic.com/> is separate from the patcher and works without it. It is hosted
by GitHub Pages, so GitHub sees your visit like any other. It asks `api.github.com` for the latest
release only when its own copy cannot be read. It has no analytics or cookies. Your browser remembers the build you chose and
the last version of each build you downloaded; that stays in the browser.

Notifications are off until you turn them on. Then the push address your browser creates (a random web
address at its push service, such as Google's or Mozilla's) is stored in a small Cloudflare database
that holds nothing else. Cloudflare sees your IP address when the browser sends it, and it is used for a
moment to limit abuse. Turning notifications off deletes the address. If the browser drops it by itself,
it is deleted at the first release for which the push service answers that it no longer exists.

## Deleting everything

- **Undo all changes** removes what LibreWrist installed and set on the watch and phone.
- Uninstalling the patcher deletes its private data, including the signing key and the private copy.
- The backup files in `Documents/OpenSHM` and the saved passwords stay until you delete them.
- The Google account copy stays after an uninstall when Google's backup is on. Delete it first on the
  **Signing key** screen if you no longer want it.
