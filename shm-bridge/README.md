# SHM Bridge — phone app + Wear OS companion

Our own pair of apps that mirror **notifications, alarms and call state** between an Android phone
and a Galaxy Watch over **one direct RFCOMM session** (no PC, no Wi-Fi), protected by mutual TLS once
the two bridges are linked (see "Secure link" below). Everything else
(SHM data, ECG/BP) travels over the GMS Data Layer created by the stock Galaxy Wearable pairing and
is not handled here: see [../docs/architecture.md](../docs/architecture.md).

```
┌──────────────────────────┐  RFCOMM + mutual TLS 1.3     ┌──────────────────────────┐
│ Phone: SHM Bridge        │ ◄─────────────────────────── │ Watch: SHM Bridge        │
│  BridgeLink (RFCOMM      │   /__bridge__/* frames       │  RfcommLink + FrameMux   │
│  server) + CommsHub      │ ────────────────────────────►│  BridgeHub               │
│  StatusProvider          │                              │  ⇄ Alarm fork (intents)  │
└──────────────────────────┘                              └──────────────────────────┘
```

No GMS: plain Java built with `javac` + `d8` + `aapt2` + `apksigner`
(`scripts/build-bridge.sh`). The one exception is the watch bridge's Health Services client
(`androidx.health:health-services-client` and its dependencies), which Gradle resolves (see "Build").

The package prefix `shminterop` is a marker: builds rewrite it to `PKG_PREFIX`
(`config.env`, see `scripts/lib/stage_prefix.py`). The examples in this README use the default.

## Build

```bash
./shm-bridge/scripts/build-bridge.sh   # writes $DIST_DIR/shm-bridge-watch.apk and -phone.apk
BRIDGE_ONLY=phone ./shm-bridge/scripts/build-bridge.sh   # only one of them (watch|phone)
```

The watch bridge bundles the Health Services client libraries. The script does not resolve Maven
dependencies itself: unless `BRIDGE_WATCH_LIBS_DIR` points at a directory with the extracted jars, it
runs `./gradlew -q :app:extractBridgeWatchLibs` in `patcher-app/` (set `JAVA_HOME` to a JDK 17 if the
default `java` cannot run Gradle) and uses that task's output. The jars go on the javac classpath and on
d8 `--classpath`; our classes become `classes.dex` and d8 dexes the jars apart into `classes2.dex`, ...
(same layout as the Gradle build). The phone bridge needs none of this.

It signs with the local keystore (`KEYSTORE` in `config.env`, generated if missing).
`versionCode` / `versionName` come from each `AndroidManifest.xml` (watch 21 / 1.19, phone 23 / 1.13).
Both builds also compile the shared sources in `common/src` (`shminterop.shmbridge.common`: link
policy, association store, identity keys, TLS).
Optional `PATCHER_CERT_SHA256`: see "Status provider" below.

## Install and grants

Install with `adb install -r` (same key and `PKG_PREFIX` as the previous install to upgrade in
place). **The authoritative list of permissions, appops, notification listeners and exemptions
is the `grants` section of [`catalogue/catalogue.json`](../catalogue/catalogue.json)** (format in
[../docs/patches.md](../docs/patches.md)); the installer app reads it from there. They must be
repeated after every reinstall. The equivalent manual commands, derived from the catalogue:

```bash
# Watch bridge (output "bridge-watch")
W=shminterop.shmbridge.watch
for p in POST_NOTIFICATIONS BLUETOOTH_CONNECT READ_PHONE_STATE ANSWER_PHONE_CALLS ACTIVITY_RECOGNITION; do
  adb -s $WATCH shell pm grant $W android.permission.$p; done
# Heart rate for the health collector: health.* on SDK 36+ watches, BODY_SENSORS* on older ones
for p in BODY_SENSORS BODY_SENSORS_BACKGROUND health.READ_HEART_RATE health.READ_HEALTH_DATA_IN_BACKGROUND; do
  adb -s $WATCH shell pm grant $W android.permission.$p; done
for op in SCHEDULE_EXACT_ALARM USE_FULL_SCREEN_INTENT SYSTEM_ALERT_WINDOW MANAGE_ONGOING_CALLS GET_USAGE_STATS; do
  adb -s $WATCH shell appops set $W $op allow; done
adb -s $WATCH shell cmd notification allow_listener $W/$W.SamsungAlarmListener
adb -s $WATCH shell dumpsys deviceidle whitelist +$W

# Alarm fork (output "alarm-fork")
F=shminterop.shmbridge.alarm
adb -s $WATCH shell pm grant $F android.permission.POST_NOTIFICATIONS
adb -s $WATCH shell appops set $F USE_FULL_SCREEN_INTENT allow
adb -s $WATCH shell dumpsys deviceidle whitelist +$F

# Phone bridge (output "bridge-phone")
P=shminterop.shmbridge.phone
for p in ANSWER_PHONE_CALLS READ_PHONE_STATE POST_NOTIFICATIONS BLUETOOTH_CONNECT; do
  adb -s $PHONE shell pm grant --user 0 $P android.permission.$p; done
for op in ACCESS_RESTRICTED_SETTINGS SYSTEM_ALERT_WINDOW; do
  adb -s $PHONE shell appops set --user 0 $P $op allow; done
adb -s $PHONE shell cmd notification allow_listener $P/$P.BridgeNotificationListener 0
adb -s $PHONE shell cmd deviceidle whitelist +$P
adb -s $PHONE shell am start-foreground-service --user 0 -n $P/.CommsService
```

Neither bridge has a launcher entry (the icon only shows in app lists; Android 10+ may show a
generic "App info" entry on the phone, which is expected). A freshly installed app is in the
stopped state and receives no `BOOT_COMPLETED` until something starts it once, so start each
bridge after installing it (the patcher does this):

```sh
adb -s $WATCH shell am broadcast -a shminterop.shmbridge.START -n $W/.BridgeAlarmReceiver -f 0x20
adb -s $PHONE shell am broadcast --user 0 -a shminterop.shmbridge.START -n $P/.CommsBootReceiver -f 0x20
```

The watch START may carry the boolean extra `--ez alarms false`, which turns alarm sync off
entirely (no fork ring, no fallback ringer, no local alarm, nothing written to Samsung's Alarm
app; `alarm/stop` is still honoured). The patcher sends it when the user leaves the alarm fork out
(and `--ez alarms true` otherwise); without the extra the setting is unchanged (default on).

The watch link starts on that action, after boot and after an upgrade (`BridgeAlarmReceiver`,
which also re-arms the mirrored alarm), and when `am start -n $W/.MainActivity` opens the status
screen. The phone service starts on the same three triggers (`CommsBootReceiver`).

### Companion mode (watch, no notification)

When the phone is associated with the watch bridge in the watch's Companion Device Manager, the
system binds `LinkPresenceService` while the phone is connected over Bluetooth. That binding keeps
the process alive (perceptible, never frozen, also in Doze), so the link runs without
`BridgeService` and without its ongoing notification (`CompanionLink`). Without an association the
bridge falls back to `BridgeService` (a `connectedDevice` foreground service whose notification has
its own channel, "Phone connection", which the user can turn off). Needs Android 13+ on the watch.

The patcher creates the association after installing the watch bridge and removes it when it
reverts the setup. By hand, once the bridge has had one authenticated session with the phone (it
records the phone's Bluetooth address, readable only by the shell):

```sh
adb -s $WATCH shell content query --uri content://$W.link          # phone_mac=..., companion=0|1
adb -s $WATCH shell cmd companiondevice associate 0 $W <phone_mac>
adb -s $WATCH shell am broadcast -a shminterop.shmbridge.START -n $W/.BridgeAlarmReceiver -f 0x20
adb -s $WATCH shell cmd companiondevice list 0
adb -s $WATCH shell cmd companiondevice disassociate 0 $W <phone_mac>   # back to notification mode
```

Updating an associated bridge (`adb install -r`) makes the Companion Device Manager drop its user
Doze exemption a few seconds later (seen on a Galaxy Watch with Wear OS 5; an unassociated package
keeps it, associating does not remove it, and `REQUEST_COMPANION_RUN_IN_BACKGROUND` does not
prevent it). The patcher puts it back after the link step; by hand, run
`adb -s $WATCH shell cmd deviceidle whitelist +$W` again after the update.

## Communications channel `/__bridge__/` (watch)

Phone notifications, alarms and calls mirrored on the watch. The protocol is documented in the
comments of `FrameMux`, `BridgeHub` and `NotifCodec` and in
[../docs/architecture.md](../docs/architecture.md).

- `RfcommLink` (kept alive by the companion binding or by `BridgeService`) connects to the phone's
  RFCOMM server according to the association state (see "Secure link"; it tries the last phone
  first, then the Companion Device Manager addresses, then the other bonded devices, and reconnects
  with back-off) and drives `FrameMux` (pure Java): it parses `[int len][short pathLen][path][data]`
  frames in both directions.
  `/__bridge__/*` frames go to `BridgeHub` (in-process); any other frame is dropped (logged once
  per session, path length only). All RFCOMM writes are complete frames under a single lock, an
  own `/__bridge__/ping` keepalive is emitted after 2 min of inactivity (and every phone ping is
  answered), and a `len` < 2 or above the session limit (4 KB before the phone's `hello`, 70 KB
  after it) or a bad `pathLen` means desynchronization and closes the session.
- `BridgeNotifier` (tag `br:<id>`, channels `br_<pkg>` DEFAULT and `br_<pkg>_hi` HIGH for
  the msg/call/alarm categories), `AlarmMirror` + `AlarmRinger` + `RingActivity` (one managed
  `setAlarmClock` at `t + 5 s`, suppressed if `alarm/ring` arrived from the phone),
  `CallMirror` (`CATEGORY_CALL` notification with Answer/Reject).
- Log: tag `SHMBridgeComms`, only path/id/package/lengths.
- Host-side tests (mux, link policy, association store, TLS channel, health core): `watch/test/run-tests.sh`.
- Health channel (`health/config`, `health/epochs`, `health/ack`; capability `health`, always
  advertised by both bridges): the phone tells the watch whether to collect with
  `health/config {"on":bool}`. `HealthCollectorService` (FGS type `health`, own low-importance
  notification channel) feeds step counter, heart rate, accelerometer and the offbody detector into
  the pure-Java `EpochAggregator` (minute epochs) and `RestModeTracker` (ACTIVE/REST); sealed epochs
  go to the file-backed `HealthOutbox` and `BridgeHub` sends them (at most 8 batches unacknowledged)
  until the phone acks. The flag survives reboot/update (`BridgeAlarmReceiver` restarts the
  collector). Runtime grants the installer must add: `ACTIVITY_RECOGNITION`, `BODY_SENSORS`,
  `BODY_SENSORS_BACKGROUND`, `android.permission.health.READ_HEART_RATE`,
  `android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND`. Contract and phone side:
  [../docs/shealth-local-sync.md](../docs/shealth-local-sync.md). Debug: broadcast
  `shminterop.shmbridge.DEBUG_HEALTH` to `BridgeActionReceiver` logs the collector state (counts only;
  `--ez now true` also seals, writes the outbox and sends pending immediately); `DEBUG_HEALTH_SIM`
  feeds simulated sensor readings into the running collector; `DEBUG_HEALTH_SYNTH` writes
  deterministic synthetic epochs (`night`/`day`) to the outbox as normal batches and sends them.

Debugging (receiver protected by `android.permission.DUMP`: only shell and the app itself;
`DEBUG_SEND` bypasses the link policy but still needs an open session):

```bash
R="-n shminterop.shmbridge.watch/.BridgeActionReceiver --include-stopped-packages"
# inject a frame as if it came from the phone
adb shell 'am broadcast '"$R"' -a shminterop.shmbridge.DEBUG_RECV --es path /__bridge__/notif/post --es json "{\"id\":\"t1\",\"pkg\":\"com.example\",\"app\":\"Example\",\"title\":\"Test\",\"text\":\"Hello\",\"cat\":\"msg\",\"actions\":[{\"i\":0,\"label\":\"Reply\",\"reply\":true,\"choices\":[\"Ok\"]}],\"dismissible\":true}"'
# send a frame to the phone
adb shell 'am broadcast '"$R"' -a shminterop.shmbridge.DEBUG_SEND --es path /__bridge__/hello --es json "{\"v\":2,\"role\":\"watch\",\"app\":19,\"caps\":[]}"'
# log the health collector state (counts only)
adb shell 'am broadcast '"$R"' -a shminterop.shmbridge.DEBUG_HEALTH'
# ...and immediately seal what can be sealed, write the outbox batch and send pending
adb shell 'am broadcast '"$R"' -a shminterop.shmbridge.DEBUG_HEALTH --ez now true'
# feed simulated sensor readings into the running collector (any subset; event time = now)
adb shell 'am broadcast '"$R"' -a shminterop.shmbridge.DEBUG_HEALTH_SIM --el steps 1234 --ei wrist 1 --ei hr 62'
# write deterministic synthetic epochs into the outbox as normal batches and send them
#   start <unix minute>, minutes <= 10080; night: on wrist, accel on, HR 50-60, 0 steps;
#   day: walking step bursts, HR 70-110, accel off
adb shell 'am broadcast '"$R"' -a shminterop.shmbridge.DEBUG_HEALTH_SYNTH --el start 29600000 --ei minutes 480 --es profile night'
adb logcat -s SHMBridgeComms
```

## Communications channel `/__bridge__/` (phone)

Phone side in `phone/src/shminterop/shmbridge/phone/`: `CommsService` (`specialUse` FGS;
link `BridgeLink`, ping `/__bridge__/ping` after 2 min idle, alarm/next and call/state),
`BridgeNotificationListener` + `NotifCodec` (notif/*, alarm/ring|stop), `CommsHub` (dispatch
and watch actions), `StatusProvider`, `CommsDebugReceiver`, `CommsBootReceiver`, and a minimal
`MainActivity` that starts the service and shows the same state as the provider.

`BridgeLink` runs the session over `RfcommServer`, which opens the RFCOMM server(s) that match the
association state (see "Secure link"), refuses unbonded peers and runs the TLS handshake. The
watch's `RfcommLink` connects by itself and its `FrameMux` delivers the `/__bridge__/*` frames. The
phone ignores frames outside the channel. SHM does not use this channel: it goes through the native
GMS Data Layer. A link counts as up after the first frame received from the watch.

Mirrored capabilities (`caps`), default `alarm`: with the watch paired through Galaxy
Wearable, notifications and calls arrive natively and mirroring them would duplicate.
Configuration (prefs `comms`, applied immediately):

```bash
P=shminterop.shmbridge.phone; r() { adb -s <phone-serial> "$@"; }
r shell am broadcast --user 0 -n $P/.CommsDebugReceiver -a shminterop.shmbridge.DEBUG_SEND \
  --es path config --es caps alarm            # or notif,alarm,call
r shell am broadcast --user 0 -n $P/.CommsDebugReceiver -a shminterop.shmbridge.DEBUG_SEND \
  --es path config --ez health false          # turn the health channel off (default on)
r logcat -s SHMBridgeComms                    # only ids, packages, paths and lengths
# status / inject a frame as if it came from the watch / send one to the watch
r shell am broadcast --user 0 -n $P/.CommsDebugReceiver -a shminterop.shmbridge.DEBUG_SEND --es path status
r shell am broadcast --user 0 -n $P/.CommsDebugReceiver -a shminterop.shmbridge.DEBUG_SEND \
  --es path /__bridge__/notif/dismiss --es json "'{\"id\":\"<id>\"}'" --ez inject true
# health channel tests (no Bluetooth link needed)
#   health-dump: stored epoch count, min/max minute and sent keys per kind (counts only)
r shell am broadcast --user 0 -n $P/.CommsDebugReceiver -a shminterop.shmbridge.DEBUG_SEND --es path health-dump
#   health-sync: derive and forward now, bypassing the 1-minute debounce
r shell am broadcast --user 0 -n $P/.CommsDebugReceiver -a shminterop.shmbridge.DEBUG_SEND --es path health-sync
#   health-epochs: inject a health/epochs frame body through the same handler as a received one
#   (only stored while the health channel is on and Health+ with the link receiver is installed)
r shell am broadcast --user 0 -n $P/.CommsDebugReceiver -a shminterop.shmbridge.DEBUG_SEND \
  --es path health-epochs --es body "'{\"v\":1,\"seq\":1,\"e\":[[29600000,0,550,3,55,56,0,1]]}'"
```

Health channel (capability `health`, contract in [../docs/shealth-local-sync.md](../docs/shealth-local-sync.md)):
both bridges always advertise `health` in their `hello`; the on/off decision travels only in
`health/config` (sent on every watch hello, also when off). `HealthSync` (owned by `CommsHub`)
stores the watch's `health/epochs` batches in `health.db` (`HealthStore`, 30 days), acks them with
`health/ack`, and at most once a minute derives records (`HealthRecords`: HR and steps per
10-minute block, sleep sessions with stages from `SleepStager`) and hands the ones Health+ has not
accepted yet to `ShealthForwarder` (ordered broadcast guarded by the
`<prefix>.shmbridge.permission.SHEALTH_LINK` signature permission; the receiver answers with the
accepted keys). Collection is on by default; turn it off with `--es path config --ez health false`
(stored as `health_off`), and `health/config` is true only while Health+ with the link receiver is
installed. The status line (and `MainActivity`, and the `health` column of the status provider)
shows the last batch seq, the stored epoch count and the last forward result. Host tests (decoder,
stager, records, synthetic watch profiles): `phone/test/run-tests.sh`.

## Status provider (phone)

`<prefix>.shmbridge.phone.status` (`StatusProvider`, exported) gives a single-row view of the bridge
state for the patcher app, and the provisioning `call` described in "Secure link". `query` checks the caller itself: it must hold the signature
permission `<prefix>.shmbridge.permission.STATUS` (declared by the phone bridge) or be signed with a
certificate listed in that permission's `knownCerts` (see below). There is no
`android:readPermission`, because the patcher app cannot request a permission whose name carries the
per-user prefix. Other callers get a `SecurityException`; insert/update/delete throw
`UnsupportedOperationException`. It never creates the hub nor starts the service or the link:
without a hub it reports zeros and empty strings.

| Column | Meaning |
|---|---|
| `service_running` | 0/1: `CommsService` is running |
| `link_up` | 0/1: RFCOMM session up and the watch has sent a frame (`BridgeLink.isUp()`) |
| `hello` | 0/1: a watch `/__bridge__/hello` was received on the current link |
| `peer_caps` | csv of the capabilities in that hello (`notif,alarm,call` subset), `""` if none |
| `caps` | csv of the phone's own mirrored capabilities |
| `last_rx_age_ms` | ms since the last frame received from the watch, `-1` if never |
| `version_code` | the phone bridge `versionCode` |
| `proto` | highest link protocol this bridge speaks (`2`); absent on older bridges |
| `link_proto` | protocol of the current session (`1` legacy, `2` TLS), `0` when down |
| `auth` | `unassociated`, `legacy`, `associated` (peer pinned, no session yet), `ok`, `peer_mismatch`, `handshake_failed` |
| `update` | `watch` when the watch bridge is too old for the secure link, `""` otherwise |
| `peer_app` | the watch bridge `versionCode` from its `hello`, `-1` if unknown |
| `id_spki` | this bridge's public identity key (base64url P-256 SPKI) |
| `id_fp` | SHA-256 (hex) of `id_spki` |
| `peer_fp` | SHA-256 of the pinned watch key, `""` when none |
| `transport` | `legacy`, `secure` or `insecure` (RFCOMM flavour of the current session), `""` when down |
| `health` | one-line health channel status (on/off, last batch seq, stored epochs, last forward result; no values) |

```bash
adb shell content query --uri content://shminterop.shmbridge.phone.status   # as the shell it needs the permission
```

**Patcher app signer.** The patcher app is signed with a different key than the bridge, so a plain
`signature` permission would not match it. Set `PATCHER_CERT_SHA256` (64 hex characters, colons
optional; `config.env`) when building: `build-bridge.sh` then declares the permission as
`signature|knownSigner` with `android:knownCerts="<digest>"` and also writes the digest to the
`<meta-data android:name="<prefix>.shmbridge.PATCHER_CERT">` inside the `<provider>` (empty in the
source manifest). `StatusProvider` reads that meta-data from its own `ProviderInfo` and lets in a caller
when `PackageManager.hasSigningCertificate(uid, digest, CERT_INPUT_SHA256)` holds (API 28+; the
`knownCerts` getter is a hidden API); the patcher app's on-device builds do the same two edits. Empty
(default) keeps plain `signature` and an empty meta-data, so only the bridge's own signature and the
STATUS permission holders get in. The meta-data check also works on API 29-30, where `knownSigner`
is ignored (the phone `minSdk` is 29).

## Secure link (protocol 2)

Each bridge creates, on first use, a non-exportable P-256 key in AndroidKeyStore (alias
`shmbridge-id`, self-signed certificate `CN=shmbridge-<role>`) and keeps it across updates. Its
public key (`id_spki`, base64url of the SubjectPublicKeyInfo DER, 122 characters) and fingerprint
(`id_fp`, SHA-256 hex) are in both status providers. Each bridge pins exactly one peer key.

**States** (`AssociationStore`, prefs `secure`):

| State | When | Link |
|---|---|---|
| `associated` | a peer key is pinned | listens/dials only the v2 UUIDs, mutual TLS, never falls back |
| `legacy` | updated from a protocol 1 bridge and never associated | protocol 1 on UUID `8b6d5c1e-3a24-4c0d-9f1b-6a7e2d5c4b3b`, insecure RFCOMM, no TLS, with the authorization checks |
| `unassociated` | fresh install, or after a revoke | neither listens nor dials until associated |

Leaving `legacy` (an association or a revoke) is permanent for that install. Changing the pinned
key restarts the link at once.

"Updated from protocol 1" is decided once, at the first run of the v2 code, from the install
timestamps (`firstInstallTime != lastUpdateTime`), because nothing inside the app survives a data
clear. So clearing the bridge's app data on an install that was ever updated, or updating a fresh v2
install before it ever ran, starts again in `legacy` instead of `unassociated`. Both need the owner
(or adb) on the device, the legacy link keeps the authorization checks, and running the patcher's
watch step links the pair again and ends legacy mode for good.

**Transport.** The phone listens on `5f1c2a8e-7d43-4b0e-a9c6-3e2d8b71f405` (secure RFCOMM) and
`c3a94e17-0b6d-4f28-8e5a-91d7f2b6a3c8` (insecure RFCOMM); the watch tries the secure one first. TLS is
mandatory on both: the insecure UUID only covers bonds where secure RFCOMM fails. TLS 1.3 only, phone
as server with client authentication, watch as client, ALPN `shmbridge/2`, a fresh `SSLContext` per
connection (no resumption), a 20 s handshake timeout, and a trust manager that accepts only the exact
pinned SPKI (the certificates are self-signed; names and dates are not checked). The peer key is
checked again after the handshake. The framing inside TLS is unchanged. The watch records the
phone address and reports `auth=ok` only after the phone's v2 `hello`, since a TLS 1.3 client only
learns that the server accepted it from the first data.

**Hello and policy.** v2 `hello` is `{"v":2,"role":"watch|phone","app":<versionCode>,"caps":[...]}`;
inside TLS a `hello` with another version or role ends the session. On the legacy link the hello stays
`"v":1` and adds `"app"` and `"proto":2` (protocol 1 peers ignore both), so each side can tell which
bridge needs an update (`update` column). On both links nothing but `hello` passes before the peer's
`hello`, each direction has a closed path list, and the capabilities in use are both sides' `caps`
intersected (`LinkPolicy`).

**Provisioning.** Only public keys move. Both providers answer `call` with `associate` (arg: the
peer's `id_spki`; validated as a P-256 point, rejected if it is the bridge's own key; idempotent),
`revoke` and `identity`; the result bundle has `ok`, `error`, `peer_fp`, `id_spki`, `id_fp` and
`changed`. The watch provider takes calls from the shell, root or the bridge itself; the phone one
from the bridge itself, the shell, root or the patcher certificate (not every STATUS holder). The
patcher's watch step does this in order (watch first, each write read back, the phone retried) and
its revert revokes both sides before uninstalling. It takes the watch key only from the `identity`
call, never from the query row (whose `status` text includes Bluetooth device names; the watch
reduces those to plain characters and puts `status` last), checks every key against its
fingerprint, and talks to the phone provider only after checking that it belongs to the phone
bridge package and is signed with the setup's key. By hand:

```sh
# phone identity (as the shell; the status query itself needs the STATUS permission)
adb -s $PHONE shell content call --uri content://$P.status --method identity
adb -s $WATCH shell content query --uri content://$W.link       # auth, peer_fp, ...; free-text status last
adb -s $WATCH shell content call --uri content://$W.link --method identity   # the watch key to pin
adb -s $WATCH shell content call --uri content://$W.link --method associate --arg <phone id_spki>
adb -s $PHONE shell content call --uri content://$P.status --method associate --arg <watch id_spki>
# undo (each side goes to "unassociated", it does not return to the legacy link)
adb -s $WATCH shell content call --uri content://$W.link --method revoke
adb -s $PHONE shell content call --uri content://$P.status --method revoke
```

**Migration** (protocol 1 = phone below 13, watch below 19):

| Phone | Watch | Result |
|---|---|---|
| 1 | 1 | protocol 1 link as before |
| 2, updated | 1 | legacy link with the authorization checks; phone status says `update=watch` |
| 1 | 2, updated | legacy link; the watch reports `update=phone` |
| 2, updated | 2, updated | legacy link until the patcher links them, then TLS |
| 2, fresh | 1 | no link (a fresh bridge never uses the legacy link): update the watch |
| 1 | 2, fresh | no link: update the phone bridge |
| 2, associated | 1 or legacy 2 | no link: run the watch step again |
| 2, associated | 2, associated | TLS; `peer_mismatch` if one side was reinstalled with a new key |

The patcher's self-test shows these states on the bridge row with the step that fixes them.

**Threat model.** The link protects against a nearby device that is bonded or can open an RFCOMM
socket to either bridge: before linking it can at most see the legacy link of updated bridges; after
linking, a peer without the pinned key cannot complete the handshake, read frames or inject commands.
A linked peer is still limited by the policy and the operation checks (only mirrored notification ids,
alarm operations only while an alarm rings, answer/reject only while a call rings). Out of scope:
anyone with adb or root on either device (they can provision any key), a compromised bridge or
patcher signing key, and malware with the STATUS permission reading the status row (it cannot
provision).

**Residual risks.**

- Updated installs keep the unauthenticated legacy link until the patcher links them; a bridge that
  is never linked again stays in legacy mode (the self-test warns about it).
- The secure session depends on the AndroidKeyStore key working as a TLS client/server key on the
  device's provider; a broken keystore leaves the bridge without identity (`no identity key`).
- The insecure RFCOMM fallback has no Bluetooth-level encryption; TLS still authenticates and
  encrypts it, but connection metadata (timing, sizes) is visible.
- Notification ids are opaque per install, but timing and frame sizes are not padded.
- Clearing a bridge's data (or updating a v2 install before its first run) returns it to `legacy`
  until it is linked again (see "States").
- If the phone refuses the watch key after the watch took the phone's, the watch no longer uses the
  legacy link and the pair stays disconnected until the watch step runs again (the patcher says so,
  and the self-test offers that step).
- A keystore error that is not clearly permanent fails the connection attempt and keeps the key;
  only an entry the keystore reports as corrupted or gone (or of the wrong kind) is replaced, which
  needs a new link from the patcher. Before Android 13 (API 33) the keystore cannot report a
  corrupted entry, so a key that stays unreadable three times, at least a minute apart, in one run
  of the bridge is treated the same way; a keystore that is down for longer than that can therefore
  also cost a new link.

## Alarm Fork (`shminterop.shmbridge.alarm`)

A fork of the Samsung Alarm app (AlarmWatch 1.3.05.5) packaged as
`shminterop.shmbridge.alarm`; it coexists with the system app. It replaces the Wear data
layer (GMS Wearable) with local intents to the bridge, using Samsung's native UI
(CAlarmAlertActivity) when a phone alarm rings. The fork is produced by the patch pipeline
from the official APK; this repo only contains its source classes under `alarm-fork/src` (see
`alarm-fork/README.md`).

**Priority chain** (in `AlarmMirror`): **AlarmFork** -> **AlarmRinger**. If the fork is
installed and the watch bridge has `SYSTEM_ALERT_WINDOW` (appop), alarms use Samsung's native UI.
Otherwise `AlarmRinger` rings as a fallback. The local alarm from `onFire` (link down) also uses
the fork when available.

Both packages (`watch` and `alarm`) are signed with the same local keystore (`KEYSTORE` in
`config.env`, generated if missing) and protected by the signature permission
`shminterop.shmbridge.permission.ALARM_LINK` (declared in the bridge, used by the fork).

## Known limitations

- With the watch paired through Galaxy Wearable, mirroring notifications and calls duplicates the
  native ones: that is why only `alarm` is mirrored by default.
- The `knownSigner` flag of the STATUS permission is ignored on Android 10 (API 29-30); the provider's
  own `PATCHER_CERT` check does not depend on it.
- Fresh bridges do not link until the patcher's watch step (or the manual commands above) pins the
  keys; the legacy link is only kept for installs updated from protocol 1.

## Layout

```
shm-bridge/
├── watch/            # Wear OS companion (Java, no dependencies)
│   ├── AndroidManifest.xml
│   └── src/shminterop/shmbridge/watch/
│       ├── MainActivity.java     # minimal status screen + start the link
│       ├── CompanionLink.java, LinkPresenceService.java # companion mode (no notification)
│       ├── BridgeService.java    # FGS (connectedDevice): fallback host of the RFCOMM link
│       ├── LinkInfoProvider.java # shell-only link facts (phone_mac, identity) + provisioning call
│       ├── RfcommLink.java       # RFCOMM client session with the phone + FrameMux
│       ├── FrameMux.java         # frame codec / session loop: RFCOMM <-> BridgeHub (pure Java)
│       ├── BridgeHub.java        # /__bridge__/ channel: dispatch, hello, send()
│       ├── BridgeNotifier.java   # mirrored notifications
│       ├── BridgeActionReceiver.java # actions/dismissals -> phone, DEBUG_SEND/DEBUG_RECV
│       ├── AlarmMirror.java, AlarmRinger.java, BridgeAlarmReceiver.java, RingActivity.java
│       ├── SamsungAlarm.java, SamsungAlarmListener.java # Samsung Alarm app integration
│       ├── AlarmFork.java        # integration with the Samsung Alarm app fork
│       ├── AlarmForkReceiver.java # receives dismiss/snooze from the fork
│       └── CallMirror.java, CallActivity.java, CallWatchService.java # incoming call (no audio)
│   └── test/                     # host-side tests (run-tests.sh): mux + common
├── phone/            # phone app (Java, no dependencies)
│   ├── AndroidManifest.xml
│   └── src/shminterop/shmbridge/phone/
│       ├── MainActivity.java     # minimal status screen (same data as StatusProvider)
│       ├── CommsService.java     # FGS: link, alarm watcher, call watcher
│       ├── BridgeLink.java       # session loop + framing + keepalive
│       ├── RfcommServer.java     # RFCOMM servers per association state + TLS handshake
│       ├── PhoneGate.java        # hello acceptance and operation checks (pure Java)
│       ├── CommsHub.java         # dispatch, state, capabilities, peer hello tracking
│       ├── StatusProvider.java   # status ContentProvider (signature permission) + provisioning call
│       ├── BridgeNotificationListener.java, NotifCodec.java, CallNotice.java
│       └── CommsBootReceiver.java, CommsDebugReceiver.java
│   └── test/                     # host-side tests (run-tests.sh): PhoneGate, TLS session
├── common/           # shared by both bridges (Java, platform APIs only)
│   ├── src/shminterop/shmbridge/common/
│   │   ├── LinkPolicy.java, Hello.java     # paths, caps, frame limits, hello validation
│   │   ├── AssociationStore.java, Provisioning.java, LinkStatus.java
│   │   ├── PeerKeys.java                   # SPKI validation, encoding, fingerprints
│   │   ├── BridgeTls.java, TlsChannel.java # TLS 1.3 engine with the pinned key, stream adapter
│   │   └── AndroidIdentity.java, AndroidPrefs.java # keystore identity, prefs (Android only)
│   └── test/                     # LinkPolicyTest, AssociationTest, TlsChannelTest
├── alarm-fork/       # source classes of the alarm fork (own short README)
│   └── src/shminterop/shmbridge/alarm/
│       ├── Link.java             # transport: /c_alarm/* in, /w_alarm/* -> bridge
│       ├── LinkReceiver.java     # BroadcastReceiver (stopped/muted/snoozeChanged)
│       └── LinkActivity.java     # invisible activity to reach the foreground (started)
└── scripts/
    ├── build-bridge.sh           # Gradle-free build (javac+d8+aapt2+apksigner)
    └── gen-call-notice-strings.py # generates the call_notice / alarm_label / bridge_strings resources
```
