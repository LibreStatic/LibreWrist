# Architecture and protocol

## Components

```
watch: patched SHM   ⇄ GMS Data Layer (stock pairing) ⇄ phone: patched SHM
watch: bridge (RfcommLink/FrameMux) ⇄ direct RFCOMM ⇄ phone: bridge (BridgeLink)
watch: Alarm fork ⇄ local intents ⇄ watch bridge
```

Everything runs between the phone and the watch; no PC is involved.

- **Watch SHM** (`com.samsung.android.shealthmonitors`): the official app, renamed so it can live
  next to the system one, with the vendor/regional checks disabled and ECG measured through the
  Health Tracking client (`watch-mod/src/shminterop/ecg/EcgAdapter.java`), because a re-signed app has
  no access to the proprietary sensor path. See [patches.md](patches.md) and
  [health-sdk.md](health-sdk.md) (Health Tracking client).
- **Phone SHM**: the official app with the same package and the same signing certificate as the
  watch one (GMS only delivers messages between matching "AppKeys": package + certificate).
- **Bridge** (`shm-bridge/`): our own apps that mirror notifications, alarms and call state. On the
  watch, alarms ring with the native UI thanks to the fork of the Alarm app
  (`shm-bridge/alarm-fork/`), driven by local intents from the bridge.

## Framing

Frames: `[int len][short pathLen][UTF-8 path][data]`, big-endian,
`len = 2 + pathLen + data.length`. Heartbeat: empty `/__bridge__/ping` frame.

Both ends only handle `/__bridge__/*` frames; any other frame is dropped (the SHM does not use this
link: it goes through the GMS Data Layer). A framing violation (`len` < 2 or above the session limit,
`pathLen` > `len - 2`) closes the session. The limit is 4 KB until the peer's `hello` is accepted and
70 KB after it (64 KB JSON plus the path).

## Bridge transport

Direct RFCOMM, no PC: the phone `BridgeLink` is the RFCOMM server and the watch `RfcommLink` probes
the bonded devices and connects; its `FrameMux` carries the session. What runs on the socket depends
on the association state (`AssociationStore`, `shm-bridge/common`):

- **Associated** (protocol 2): each bridge has a non-exportable P-256 identity key in AndroidKeyStore
  and pins exactly one peer key. The phone listens on `5f1c2a8e-7d43-4b0e-a9c6-3e2d8b71f405` (secure
  RFCOMM) and `c3a94e17-0b6d-4f28-8e5a-91d7f2b6a3c8` (insecure RFCOMM, a transport fallback only);
  both sides run mutual TLS 1.3 (platform `SSLEngine`, ALPN `shmbridge/2`, the exact pinned SPKI, no
  resumption, 20 s handshake timeout) and the frames travel inside TLS. There is no fallback to the
  legacy link.
- **Legacy grace**: a bridge updated from protocol 1 that was never associated keeps the old link
  (insecure RFCOMM, UUID `8b6d5c1e-3a24-4c0d-9f1b-6a7e2d5c4b3b`, no TLS) with the authorization checks
  below, and reports `auth=legacy`. An association or a revoke ends this mode for good.
- **Unassociated** (fresh install or revoked): the bridge neither listens nor dials.

The patcher links the two bridges as a trusted introducer: it reads each bridge's public key and
pins it on the other one (watch over adb `content call`, phone through the status provider's
`call`), then waits for `auth=ok` on both sides. Private keys never leave the keystores. Details,
the migration matrix and the threat model: [shm-bridge/README.md](../shm-bridge/README.md).

On every link, nothing but `hello` goes either way before the peer's `hello`; afterwards each
direction has a closed list of paths and the capabilities in use are the intersection of both sides'
(`LinkPolicy`). The phone only acts on notification ids it mirrored, alarm operations need a ringing
alarm, call answer/reject need a ringing call, and unbonded peers are refused.

Both ends send their own `/__bridge__/ping`
keepalive after 2 min without outgoing frames, and the watch answers every phone ping; the phone
drops a session that sent nothing in 6 min of awake time (RFCOMM has no read timeout). A lost
Bluetooth link closes the socket by itself, so the keepalive only catches a session that stopped
answering. Keep the period in minutes: every frame from the phone wakes the watch CPU, and the
earlier 2.5 s keepalive kept it awake about 70 % of the night with the screen off (~9 %/h).

What keeps the watch side alive: when the phone is associated with the watch bridge in the watch's
Companion Device Manager (the patcher does it over adb after installing the bridge, with the phone
address the bridge records after its first authenticated session and exposes to the shell through
`<prefix>.shmbridge.watch.link`), the system binds the bridge's `CompanionDeviceService` while the
phone is connected, and the process stays perceptible without a notification. Without an
association the link runs in a `connectedDevice` foreground service with an ongoing notification.
The binding alone does not keep a Samsung watch from freezing the bridge (`FreecessController` in the
log): a frozen bridge reads nothing from the phone until the screen turns on, one of its alarms
fires or the phone reconnects. Packages on the Doze allow-list are not frozen. The Companion Device
Manager rewrites that entry on every connect, disconnect and update of an associated app: it adds
the app only if it requests `REQUEST_COMPANION_RUN_IN_BACKGROUND` and its device is connected, and
removes it otherwise. The bridge requests it since 1.20, so each reconnection restores the
exemption. An update still drops it until the next one, so the patcher applies it again after the
link step.
The patcher's revert removes the association before uninstalling the bridge.

The only configuration is the mirrored capabilities (`caps`), changed through the bridge debug
receiver (`path=config`); see `shm-bridge/README.md`.

## Status provider (phone)

The phone bridge exposes a `ContentProvider`, `<prefix>.shmbridge.phone.status`, readable by
callers that hold the signature permission `<prefix>.shmbridge.permission.STATUS` or are signed with
the certificate whose SHA-256 is in the provider's `<prefix>.shmbridge.PATCHER_CERT` meta-data (the
patcher app's, set with `PATCHER_CERT_SHA256` by `build-bridge.sh` and by the on-device engine); the
provider checks this in code with `hasSigningCertificate`. One row: service running, link up, watch
`hello` received, peer and own capabilities, ms since the last received frame, the bridge
`versionCode` and the secure-link columns (`proto`, `auth`, `id_spki`, `peer_fp`, ...). Its
provisioning `call` (`associate`, `revoke`, `identity`) is stricter: only the bridge itself, the
shell, root or the patcher certificate. It never creates the hub or starts the link. Columns and details:
[shm-bridge/README.md](../shm-bridge/README.md).

## `/__bridge__/` channel — messages (UTF-8 JSON, ≤ 64 KB per frame)

When the link opens, each side sends `/__bridge__/hello`
`{"v":2,"role":"watch|phone","app":<versionCode>,"caps":[...]}` (on the legacy link `"v":1` plus
`"proto":2`, which protocol 1 peers ignore); a `hello` with the wrong version or role inside TLS ends
the session; idempotent state (`notif/sync`, `alarm/next`) is
resent in full after every `hello`. With GMS active, Galaxy Wearable already mirrors notifications
and calls natively, so by default the phone only announces `caps=["alarm"]`.

### Notifications
- Phone → watch: `notif/post` (stable id = 16 hex chars of HMAC-SHA256 of the StatusBarNotification
  key with a per-install random salt; a `post` with the same id updates), `notif/remove`, `notif/sync` (authoritative id list).
- Watch → phone: `notif/dismiss`, `notif/action`, `notif/reply`, `notif/open` (the last one needs
  the BAL exemption on the phone: appop `SYSTEM_ALERT_WINDOW allow`).

### Alarms
States, events and invariants of the fallback alarm: [alarm-state-machine.md](alarm-state-machine.md).
- Phone → watch: `alarm/next` `{"t":<epoch ms>|null}` (the watch schedules its own alarm at
  `t + 5 s` that rings even if the link is down; `t` is null unless the next alarm clock belongs
  to the Clock app, since other apps' `setAlarmClock()` never post a ring. The watch keeps the
  snooze of a ring that happened only on the watch apart from `t`: `alarm/next` replaces or
  clears only `t`, and each of the two has its own platform alarm, armed as soon as it is saved,
  so a fire of one never has to arm the other. Each fire
  carries the fire time it was armed for, which names its occurrence (a fire armed by watch
  bridge 1.18 carries none and is handled as the saved `t`'s, as in 1.18), and a fire whose
  occurrence is no longer saved is dropped, so a fire dispatched before a replacement neither
  rings early, rings twice nor clears it. An unchanged `t` keeps its occurrence; the watch
  still asks Android again, since nothing saved proves an earlier arming was accepted. Reaching
  a fire time is not taken as delivery: an occurrence leaves only when its fire is consumed or
  `alarm/next` replaces it, and an overdue one is armed again so the platform delivers it at
  once; only a re-arm after boot, an update or an exact-alarm permission change drops
  occurrences more than 10 min overdue. The
  fallback counts only phone rings sent to the fork as coverage, never the watch's own rings.
  After an upgrade from watch bridge 1.18, which kept such a snooze in the phone's slot, a saved
  time within one snooze of now is copied as a possible snooze before anything else changes the
  saved times. The first `alarm/next` settles it (the phone sends its alarm on every hello, so
  that update follows the reconnection): the same time means it was the phone's alarm and the
  copy leaves; another time keeps it as a snooze. Phone bridge 1.15
  can send these updates without a new callback, so it needs watch bridge 1.19), `alarm/ring` (the watch
  uses its `ts`, the notification's post time, as the alert's time, not the saved slot, which a
  newer `alarm/next` may have moved on; its `ring` names this ring of the id, which the Clock app may
  reuse),
  `alarm/stop`. The ring is a Clock app notification of category alarm with a full-screen intent, the insistent
  flag, or ongoing with a snooze action (`ClockRing`). Xiaomi's Clock sets no category, so its
  `channel_id_deskclock_alarm` channel counts instead; the snooze countdown, which reuses the ring's id on
  another channel, ends the ring. Snooze and Dismiss are found by their titles; in a language the titles do
  not cover, Xiaomi's ring gives them by position (always Dismiss, then Snooze), since its Clock only opens on
  the `AlarmClock` intents and an ongoing notification cannot be cancelled. Time window: the phone only sends `alarm/ring` when the Clock notification is
  posted within 2 min before to 10 min after a known trigger time of the same Clock app (one history per owner package; a snooze is recorded as
  a trigger time too; history of 24 h, kept because the Clock app advances its next alarm when
  it fires; a future trigger that the next alarm no longer reports was moved or cancelled and is
  dropped); a Clock "upcoming alarm" reminder posted while the next known trigger is still
  ahead is not a ring and is not mirrored at all (its Snooze/Dismiss actions belong to the
  alarm capability). Only a new occurrence is checked: an id already ringing keeps ringing until
  the Clock app removes it. A reminder is at most 65 min before its trigger. The check uses the notification's post time (a ring replayed after a
  reconnect keeps its start), and only a trigger known before the post makes it a reminder; a
  null next alarm drops the triggers still ahead. With no known trigger time the ring is
  accepted. The check runs on the phone only: the watch's view of the schedule (`alarm/next`)
  can be stale after a disconnect. Xiaomi's Clock also registers its pre-alerts (1 h and 15 min ahead)
  with `setAlarmClock`, so `getNextAlarmClock()` reports the pre-alert; the phone then takes the
  real time from `Settings.Global` `next_alarm_clock_long` when later, even across a silent
  bedtime reminder. Explicit zero clears the mirrored alarm; missing, unreadable or older
  values keep Android's time. While Android's next alarm clock names no Clock app (HyperOS sets one about
  5 min ahead when the screen locks, and Xiaomi's snooze has no show intent), the time comes from that
  setting alone, unless it is past or earlier than Android's: an alarm still set for then would be the
  one Android reports. Without the setting the watch gets no time. The bridge observes the setting because editing the morning
  alarm need not change Android's next event while bedtime is pending. For gaps over 65 minutes it reads both
  times again after 1.5 seconds before publishing, to avoid transient mismatches during edits.
  Live notification history uses Android’s trigger for these wide gaps, even during confirmation,
  so a late ringing notification cannot become a pre-alert merely by crossing the cutoff.
  A newly settled wide gap gets one extra read after 10 seconds to catch delayed writes
  without a callback. A callback or hello request stays pending through the 1.5-second retry,
  which then records and sends like that request. The 10-second read alone never adds a
  trigger to the live history, so it cannot turn a late genuine ring into a pre-alert, and it
  sends only a time the phone's link queue has not accepted yet (accepted means queued, not
  written; if a queued frame is discarded before it is written, the next hello asks for the time
  again). A watch-only snooze is safe either way: the
  watch keeps it apart from the phone's alarm. A refused send is not counted as sent, so a later read, a timer read
  included, still sends the time; an accepted time is sent again only for a callback or a new hello. A
  pair that starts settling cancels an older pending follow-up.
  Cancellation clears confirmation state. No prior schedule is persisted
  as evidence of an edit: enabling Bedtime can also move Android’s next event earlier.
  A persistently stale setting cannot be distinguished from a silent reminder by time alone.
- Watch → phone: `alarm/snooze`, `alarm/dismiss`, with the `ring` the user acted on. The phone checks
  it on arrival and before each step, so a late action or a retry never reaches a later ring under
  the same id (an older watch bridge sends no `ring`: the one ringing on arrival). (The phone tries the Clock app notification
  action, then `ACTION_SNOOZE_ALARM`/`ACTION_DISMISS_ALARM` to the app that rings, and finally `cancelNotification`).
- UI priority on the watch: Alarm fork → `AlarmRinger` (our own fallback). The fork shows one
  alert, so the watch's own fallback ring does not take it over while it shows a phone alert, or
  within 2.5 s of a stop it may still apply: `AlarmRinger` rings instead. A phone `alarm/stop`
  reaches the fork only while its alert is that phone alarm's, as in `AlarmRinger`.
- Fork ⇄ bridge (local intents, protected by the signature permission
  `<prefix>.shmbridge.permission.ALARM_LINK`):
  - Bridge → fork: `/c_alarm/started` and `/c_alarm/front` (startActivity to `LinkActivity`),
    `/c_alarm/stopped|muted|snoozeChanged` (broadcast to `LinkReceiver`). `stopped` names the alert
    it ends and its last start (the `alert` and `start` extras), checked when it is carried out. `front` brings the
    ringing alert back on top after the bridge dismisses a copy of the alarm in Samsung's Alarm
    app, because the dismiss opens that app over the alert, and when the last call on the watch
    ends, because the call screen (and the watch face, after Home) covers it. While it rings, the
    fork also shows a silent notification that opens the alert, during a call too.
  - Fork → bridge: `/w_alarm/dismiss|snooze`, with the `alert` extra that the start named.
    A late action still goes to the alert it was taken on, even after the next ring took the
    fork. A replay of a live phone ring keeps its name, and an action on a phone ring the phone
    has already ended is not sent. `/w_alarm/failed` names a start (the `start` extra) that failed, or was dropped after its stop,
    inside the fork: the alert it replaced is still showing and is the current one again, and
    `AlarmRinger` rings the one that failed.
  - Samsung's dismiss only reaches its alert screen. So a copy that is already ringing is dismissed
    before the fork rings. A copy hidden behind the fork's alert is dismissed while the fork is
    stopped for a moment; the fork's own dismiss from that stop is not sent to the phone.
- The steps above run from `Handler` timers, which stop while the CPU is suspended. The watch bridge
  therefore holds a partial wake lock (`AlarmWake`, 30 s) from each `alarm/ring`, each local fire
  that rings, and each `alarm/stop` within 30 min of a phone ring.

### Calls
- Phone → watch `call/state` `{"s":"ringing|offhook|idle"}`; watch → phone `call/answer`,
  `call/reject`. With HFP connected between both devices the system handles audio and UI; our own
  screen is the fallback without HFP.

### Privacy
Notification bodies, names and numbers are never logged: only id, package, path and lengths.

## Acquiring input APKs (patcher app)

The Acquire step verifies every input against the catalogue sha256 (the only trust anchor) whether it
comes from a picked file or a download. Downloads come from the guided browser: one WebView
(`ApkMirrorWebView`), one coach UI (`GuidedBrowserHost`) and one `RedirectChain`, all parameterized by a
`SiteGuide` (`data/SiteGuide.kt`, pure JVM): start URL, navigation allow-list, coach step, download
verdict, which hosts may serve the file, and `normalizeDownloadUrl`. `InputSource` (`ApkMirror`, `Yyb`)
maps a navigation argument (`Route.guidedBrowser(inputId, source)`) to its guide, and `InputApp.sources()`
lists the sources an input is on, primary first (the first one is the main button on the card, the rest
go in the "more ways" menu).

- `ApkMirrorGuide`: https `apkmirror.com` pages, 3-step coach, redirect hop to its CDN.
- `QqGuide` (YingYongBao, opt-in per input with `obtain.yyb`): start page
  `https://a.app.qq.com/o/simple.jsp?pkgname=<package>`, pages on `a.app.qq.com` / `sj.qq.com` only.
  The page links straight to `imtt[N].dd.qq.com/.../<32 hex>.apk` over http; that link is upgraded to https
  (the CDN serves the same file) and accepted only for a whole-file name, never `_offset_` partial
  mirrors or `microdown.myapp.com`. No redirect hops, no cookies. 2-step coach; no version parsing, the
  sha256 decides.

Both end in `AcquireViewModel.downloadFrom` -> `InputStore.download` over `ApkDownloader` (https only).

## Patcher app builds and the interactive guide

One source tree builds three packages (`patcher-app/app/build.gradle.kts`):

| Flag | Package | Update asset prefix | Accessibility service |
|---|---|---|---|
| (none) | `io.openshm.patcher` | `openshm-patcher` | none |
| `-PnoGuide` / `PATCHER_NO_GUIDE=1` | `io.openshm.patcher.noguide` | `openshm-patcher-noguide` | none |
| `-Pguide` / `PATCHER_GUIDE=1` | `io.openshm.patcher.guide` | `openshm-patcher-guide` | Tic's guide |

The guided Wireless debugging setup (`device/SetupProbe.kt`, the step card and the status notification)
is the same in all three. Settings hand-offs go through `rememberSettingsLauncher`
(`device/guide/SettingsLauncher.kt`): `guideRoute` keeps every request plain unless the build has the
guide (`BuildConfig.GUIDE_AVAILABLE`), the request names a walk-through (`LaunchRequest.guide`) and Tic's
tips are on; then it goes to the bound `GuideHost`.

Only the guide build compiles `app/src/guide` (the `GuideAccessibilityService`, its tracker, scripts and
overlay, their strings and `xml/guide_accessibility.xml`, and a manifest that declares the service and
queries `com.android.settings`), plus `src/testGuide` and `src/guideDebug`. It binds `installedGuide` to
`AccessibilityGuide`, which shows the disclosure dialog before opening Android's accessibility settings
and starts a `GuideSession` for each guided hand-off; the service stays inert without one. Every other
build compiles `src/guideOff`, which binds `installedGuide` to `NoGuide`, so their APKs contain neither
the service nor its code.

## Watch settings link (self-test row and repair)

**Cause.** Google Play services on the watch publishes a trust list (the `/trusted_packages` Data Layer item) that
says which phone package may read a watch package's Data Layer items. If the phone never received or processed it,
Galaxy Wearable's watch plugin reads nothing for every watch setting and silently drops changes. This happens when a
watch returns to a phone after it was moved to other phones: the phone keeps its sequence high-water mark, so the
watch does not send the old item again. It resends the list only when the content changes.

**Detection.** The self-test reads the same Wear Data Layer dump as the capability check (once per run, parsed in
memory only). Its section "Nodes with trusted peers data processed" lists node ids without a separator, so the
watch's id is tested with `contains`; Google Play services states no fixed id width that would allow splitting them. The id comes from the watch's own dump, so another watch on the same phone does
not answer for it; only without a watch over ADB are all the watches the phone sees checked. A dump without the section is reported as not checkable. The row is a warning,
never a failure, and is "not needed" when no watch plugin is installed on the phone.

**Repair.** The patcher bundles a codeless helper (`patcher-app/trust-refresh`, package `io.openshm.trustrefresh`)
that declares `wear-trusted-peer-packages` naming only itself with an all-zero certificate digest: it changes the
list and trusts nobody. The helper is signed on the phone with the user's key, installed on the watch, and always
uninstalled again, also after a failure or cancellation. When that is not possible (the app process dies, or the
watch disconnects), the self-test's row for copies of earlier setups finds the helper on the watch and offers to
remove it, and "Undo all changes" removes it too; only a helper that one of our recorded keys signed is removed,
and that is looked up again right before every uninstall. While its signer cannot be read, the undo leaves it alone
and does not count as complete; when it stays unreadable, the helper has to be uninstalled from the watch by hand.
The keys that signed a helper are kept in a list of their own that only grows and counts for no other app, so a
left helper stays recognisable after a key change, a repair on another watch or an undo. Every command goes to a
connection whose watch was just checked to be the one the repair started with; the undo does the same for the watch
whose list the user reviewed. A new repair starts only after the cleanup of an earlier one has ended. The signer is
compared by the short certificate hash that `dumpsys package` prints, as for every other copy on the watch. The
phone is polled every 5 seconds, up to 60 seconds of pauses; the time each read of the phone takes comes on top.
The uninstall publishes the list once more, so when the first wait did not find it, the phone is polled for up to
30 more seconds of pauses after that. Either wait ends as soon as the list was processed. The checks then run
again, and the row says that the repair was not enough only when they still find the list missing. A helper left on
a watch that is then replaced by another one stays there until that watch is connected again and the user presses
Fix in the self-test or undoes all changes. When LibreWrist itself was uninstalled in between and the signing key
is not restored, the helper counts as an unknown app and has to be uninstalled from the watch by hand.

## Device-free tests

- `shm-bridge/watch/test/run-tests.sh` — watch mux, link policy, association store, TLS channel.
- `shm-bridge/phone/test/run-tests.sh` — phone operation checks and the phone TLS session.
