# Health+ watch link (phone bridge emulates a registered watch)

Health+ (7.2.0.045) normally talks to a Galaxy Watch through the Google Play services Wearable API
(message client, capability client). The renamed copy installed by this project is not known to
the watch's Samsung Health Monitor over that API, so the features that need a *connected* watch
(for example the Running coach test) found no device. This link replaces the transport: Health+
sends to and receives from our phone bridge by broadcasts, and the bridge answers as if it were a
registered watch. This document is the Health+ side only (patches `shealth-link-components` row
11 and `shealth-watch-link` row 13 in [patches.md](patches.md), the injected `WatchLink` and
`WatchLinkReceiver` in `shm-bridge/shealth-link`). The data route of
[shealth-local-sync.md](shealth-local-sync.md) (steps, heart rate, sleep) is separate and unchanged.

## Broadcast contract

`<prefix>` is the package prefix of the build (`shminterop` in the sources, `PKG_PREFIX` after
staging). Both receivers are exported and guarded by the same signature permission
`<prefix>.shmbridge.permission.SHEALTH_LINK`, which both apps declare, so only the two apps
signed with the same key can use them.

| Direction | Receiver | Action | Extras |
| --- | --- | --- | --- |
| bridge to Health+ | `<prefix>.shmbridge.shealth.WatchLinkReceiver` in Health+ (`<prefix>.shealth`, process `:remote`) | `<prefix>.shmbridge.shealth.WATCH_IN` | `node` (String), `path` (String), `json` (String) |
| Health+ to bridge | `<prefix>.shmbridge.phone.WatchOutReceiver` in the bridge (`<prefix>.shmbridge.phone`), explicit broadcast | `<prefix>.shmbridge.phone.WATCH_OUT` | `node` (String), `path` (String), `json` (String), `seq` (int) |

- Inbound: `node` is the watch's `connection_id` (the node id Health+ uses), `path` is the
  Samsung wearable path (`/samsung_health/capability`, `/samsung_health/wearable_message`) and
  `json` the message body exactly as the watch would send it. The receiver queues the call on one
  worker thread (a capability is always injected before the messages after it) and ends with
  `connectivity.b.i.a(node, path, json)`. Missing extras are ignored.
- Outbound: Health+ sends every message through one handler; the hook hands it to
  `WatchLink.send(node, path, json, seq)`. If `node` is the stored emulated node the message is
  broadcast to the bridge (with `sendBroadcast(intent, permission)`) and the stock send is skipped.
  `seq` is the sequence number of the request; a reply must carry the same `sequence_num`.
  Any other node (a real Wear OS watch) is not touched. Nothing is thrown into Health+, and logs
  (tag `ShmBridgeWatch`) carry the path, the sequence number and the size only.
- Who stores what: Health+ stores the emulated node (the capability's `connection_id` and
  `device_id`) in a private SharedPreferences file (`shmbridge_watch_link`), because `:remote`
  restarts, and its own device registry stores the capability (`dp_wearable_deviceCapability_<id>`).
  The bridge owns the identity: the bonded watch MAC, the device id and connection id, and the
  sequence numbers of the requests it still has to answer.

## Registration sequence

1. The bridge sends one `WATCH_IN` broadcast with `node` = the `connection_id`, `path` =
   `/samsung_health/capability` and the capability JSON below.
2. On a worker thread `WatchLinkReceiver` initialises the vendor layer (`device.e.h()` builds the
   device registry and the connection helper, `message.a.c()` runs the message manager's class
   initialiser, which installs the inbound message listener), remembers the node, then calls
   `connectivity.b.i.a`.
3. Health+ parses the capability: it stores it, maps the node to the device, marks the device
   registered and connected, and emits the register and connected events (about the same as when a
   Wear OS watch answers a capability request). `capability_type` must be
   `com.samsung.shealth.RESPONSE_CAPABILITY`; a request type would start the GMS exchange.
4. From then on the bridge sends messages with `path` =
   `/samsung_health/wearable_message` and a body like the example below, and answers the requests it
   gets on `WATCH_OUT`.

Capability JSON (keys read by Health+ 7.2.0.045; values marked "any" are free):

```json
{
  "capability_type": "com.samsung.shealth.RESPONSE_CAPABILITY",
  "protocol_version": 4.51,
  "device_id": "<stable non-empty id>",
  "connection_id": "<non-empty node id, same as the broadcast node>",
  "model_name": "Galaxy Watch",
  "model_number": "SM-R000",
  "device_type": 10032,
  "device_category": 40001,
  "device_manufacturer": "Samsung",
  "bluetooth_address": "<real MAC of the bonded watch>",
  "bluetooth_name": "Galaxy Watch",
  "wearable_message": {
    "message_support": true,
    "message_version": 5.03,
    "message_compression": false,
    "message_size": 1024
  },
  "tracker_feature": { "sport": { "periodization_training": {
    "supported_types": [1002], "can_skip_running_test": true, "schedule_version": 1 } } },
  "data_sync_support": true
}
```

Required: `capability_type` (RESPONSE), `device_id` and `connection_id` (non-empty: a non-empty
connection id is what makes Health+ route sends through the hooked path), `model_name`,
`wearable_message.message_support = true`, `device_category` 40001 / `device_type` 10032 (a watch
category), `bluetooth_address`. `message_version` is read up to 5.03 and `message_compression`
false keeps bodies plain text. The remaining keys (`shealth_version`, `compression`, `binning`,
`config`, ...) may be empty strings.

Message body (`path` `/samsung_health/wearable_message`; `sequence_num` must equal the `seq` of the
request being answered):

```json
{
  "message": "RESPONSE",
  "type": "DATA",
  "sender": "<receiver of the request>",
  "receiver": "<sender of the request>",
  "sequence_num": 123456789,
  "version": 5.03,
  "source_node": "<device_id>",
  "destination_node": "<prefix>.shealth",
  "body": "{\"coachId\":\"...\",\"message\":\"skip_level_test\",\"result\":\"success\"}"
}
```

`destination_node` is the renamed Health+ package name (or empty). Bodies larger than 0x9c4000
bytes are dropped by Health+.

## What the patches do on the Health+ side

- Row 11 adds the exported `WatchLinkReceiver` in `:remote` (the process of the vendor wearable
  services) next to `LinkReceiver`, with the same permission. The manifest receiver lives in the
  existing `shealth-link-components` pattern: the China profile does not have that pattern, so it
  stays unchanged.
- Row 13 hooks the send handler and neutralises the three GMS calls that would act on our node
  (the capability callback, the getAllCapabilities refresh and the capability exchange). Real Wear OS
  watches therefore stop registering through Google Play services in this profile.
- `WatchLink` has its own application context from the receiver; when a send happens first, it
  falls back to the app's `ContextHolder`, which `Application.onCreate` sets in every process.

## Known limits

- Features where the watch must run something (the Running coach test, workouts, anything that
  starts an activity or reads a sensor on the watch) need the bridge to answer. Health+ only sends the
  request; without a reply it times out, and the bridge side is a separate slice.
- The watch must be bonded (paired) to the phone over Bluetooth in Android, and
  `bluetooth_address` must be its real MAC: the bonded-device filters in Health+ drop a device whose
  address is not bonded.
- The Health+ setup (OOBE) must be completed: before that Health+ answers every message with an
  initialisation error.
- The emulated node is not a Wear OS node, so Health+ cannot discover it: the bridge has to send the
  capability itself. Whether it must resend it after every Health+ restart (the stored capability
  survives, the in-memory connected list is rebuilt) is to be checked on a device.
- Health+ may keep the real stock Health app next to it; this link does not touch that app.
