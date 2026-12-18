# Health+ watch link (phone bridge emulates a registered watch)

Health+ (7.2.0.045) normally talks to a Galaxy Watch through the Google Play services Wearable API
(message client, capability client). The renamed copy installed by this project is not known to
the watch's Samsung Health Monitor over that API, so the features that need a *connected* watch
(for example the Running coach test) found no device. This link replaces the transport: Health+
sends to and receives from our phone bridge by broadcasts, and the bridge answers as if it were a
registered watch. The Health+ side is patches `shealth-link-components` row 11 and `shealth-watch-link` row 13 in
[patches.md](patches.md), with the injected `WatchLink` and `WatchLinkReceiver` in
`shm-bridge/shealth-link`; the phone bridge side is described under
[Phone bridge side](#phone-bridge-side). The data route of
[shealth-local-sync.md](shealth-local-sync.md) (steps, heart rate, sleep) is separate and unchanged.

## Broadcast contract

`<prefix>` is the package prefix of the build (`shminterop` in the sources, `PKG_PREFIX` after
staging). Both receivers are exported and guarded by the same signature permission
`<prefix>.shmbridge.permission.SHEALTH_LINK`, which both apps declare, so only the two apps
signed with the same key can use them.

| Direction | Receiver | Action | Extras |
| --- | --- | --- | --- |
| bridge to Health+ | `<prefix>.shmbridge.shealth.WatchLinkReceiver` in Health+ (`<prefix>.shealth`, process `:remote`) | `<prefix>.shmbridge.shealth.WATCH_IN` | `node` (String), `path` (String), `json` (String); chunked only: `chunk_id` (String), `chunk_index` (int), `chunk_count` (int) |
| Health+ to bridge | `<prefix>.shmbridge.phone.WatchOutReceiver` in the bridge (`<prefix>.shmbridge.phone`), explicit broadcast | `<prefix>.shmbridge.phone.WATCH_OUT` | `node` (String), `path` (String), `json` (String), `seq` (int); chunked only: `chunk_id` (String), `chunk_index` (int), `chunk_count` (int) |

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

### Chunked payloads

A broadcast extra travels in one binder transaction, and the binder buffer is about 1 MB per process
(a String is stored as UTF-16, 2 bytes a char). Health+'s sync `SYNC_DATA` request alone was 2.8 M
chars and failed with `FAILED BINDER TRANSACTION` / `Binder buffer full`. Both directions therefore
use the same scheme:

- A `json` of at most 100,000 chars goes as before: one broadcast, no chunk extras (the old
  contract, so older peers keep working for small messages).
- A bigger `json` is cut into parts of at most 100,000 chars (about 200 KB as UTF-16), one
  broadcast per part. Every part has the same action, `node`, `path` and `seq` and its own slice of
  `json`, plus `chunk_id` (random per message), `chunk_index` (0-based) and `chunk_count`.
- Parts are sent one after the other from the sending thread. `sendBroadcast` is a synchronous
  call that returns once the system has taken the part, so only one part is in the sender's binder
  buffer at a time and no extra delay is needed; the receivers are manifest receivers, which the system
  delivers one at a time. A failed part stops the message (the receiver drops the incomplete set).
- The receiver (`WatchLinkReceiver` in Health+, `WatchOutReceiver` in the bridge) keeps the parts
  by `chunk_id`, in any order. A duplicate part is ignored. When all `chunk_count` parts are present
  it joins them and processes the message once, on the same single worker as unchunked messages, so
  order is kept (parts of a message are all sent before the next message).
- Limits: an incomplete set is dropped 60 s after its first part; at most 16 open sets and 32 Mi
  chars buffered in total (the oldest sets go first, a single part over the cap is dropped); at most
  1000 parts per message; a part with a bad index or a changed `chunk_count` is ignored. Logs carry
  sizes, part counts and the number of open sets only, never values.
- The logic is one pure-Java helper per side (`shminterop.shmbridge.shealth.Chunks` in Health+,
  `shminterop.shmbridge.phone.WatchChunks` in the bridge): the two copies are identical apart from
  the package and class name, and `ChunksTest` (run by `shm-bridge/phone/test/run-tests.sh`, which
  also compiles the Health+ copy) fails if they drift apart.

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
  "tracker_feature": { "sport": { "remote_control_version": 1, "periodization_training": {
    "supported_types": [1002], "can_skip_running_test": true, "schedule_version": 1 } } },
  "config": { "os": "wear_os", "os_version": "" },
  "data_sync_support": true
}
```

Required: `capability_type` (RESPONSE), `device_id` and `connection_id` (non-empty: a non-empty
connection id is what makes Health+ route sends through the hooked path), `model_name`,
`wearable_message.message_support = true`, `device_category` 40001 / `device_type` 10032 (a watch
category), `bluetooth_address`, and `remote_control_version` inside `tracker_feature.sport`:
the sport message sender (Running coach start and skip) only picks a watch whose sport feature
contains that key, and sends nothing otherwise. `message_version` is read up to 5.03 and `message_compression`
false keeps bodies plain text. `config` must be a JSON object (Health+ reads `os` and
`os_version` from it; an empty string makes it log a JSON error). The remaining keys
(`shealth_version`, `compression`, `binning`, ...) may be empty strings.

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

## Phone bridge side

Code in `shm-bridge/phone` (package `<prefix>.shmbridge.phone`):

| Class | Role |
| --- | --- |
| `ShealthWatch` | Android glue: sends `WATCH_IN` broadcasts, preferences (`watch_link`), timers, debug state. Owned by `CommsHub` (`CommsHub.watch()`) |
| `WatchState` | Pure: persisted `device_id`, `connection_id` and the watch MAC; builds the capability JSON |
| `WatchOutReceiver` | Exported receiver for `WATCH_OUT`, guarded by the `SHEALTH_LINK` signature permission; returns at once (`goAsync`) and hands the message to one worker thread |
| `WatchDispatcher` | Pure: routes by path; wearable messages go to the handlers registered for the envelope `receiver` |
| `WatchEnvelope` | Pure: parses the envelope (plain or gzip + Base64 body) and builds the RESPONSE |
| `WatchMessageHandler`, `WatchReplier` | The plug-in interface (below) |
| `RunningCoachHandler` | Pure: the Running coach handler (below) |
| `WatchSyncHandler` | Pure: the data sync handler: acks, schedule cache, pending result rows, our SYNC_DATA (see "Data sync") |
| `WatchJson` | Pure: small JSON reader and writer, so the logic runs on the host JVM (`shm-bridge/phone/test`) |

Identity. `device_id` and `connection_id` are random UUIDs made once and kept in the bridge's
preferences; the capability's `node` is the `connection_id`. `bluetooth_address` is the upper-case
MAC of the watch on the RFCOMM link (`BridgeLink.Conn.peerAddress()`, the bonded remote device
`RfcommServer` already requires), remembered from the last link so registration works while the
link is down. A MAC is never made up: without one nothing is registered
(`WatchState.capabilityJson` returns null). `model_name` is fixed (`Galaxy Watch`,
`SM-R000`), because this document does not say whether Health+ checks a model allowlist on the
registration path; the watch's real Bluetooth name goes into `bluetooth_name` only. The keys the
capability section lists as "may be empty strings" (`shealth_version`, `compression`,
`binning`, `config`) are sent as empty strings.

When the capability is sent (always to Health+'s `WatchLinkReceiver`, path
`/samsung_health/capability`, only when Health+ with that receiver is installed):

- when the RFCOMM link comes up (`CommsHub.onLinkUp`), which also records the MAC;
- when the link service starts (`CommsService.onCreate`), if a MAC is known;
- every 30 minutes while the service runs (`ShealthWatch.PERIOD_MS`), because the `:remote`
  process loses its in-memory connected list when it restarts. Health+ stores the capability and
  rebuilds the list, so a repeat should be harmless, but that a repeated capability is idempotent
  on a live device is not yet verified on a device;
- when Health+ sends a capability message whose `capability_type` contains `REQUEST`.

Outbound messages (`WATCH_OUT`). Path `/samsung_health/wearable_message`: the envelope is parsed
(keys `message`, `sequence_num`, `sender`, `receiver`, `version`, `source_node`,
`destination_node`, `device`, `type`, `body`; a gzip + Base64 body is inflated, a plain one
kept) and passed to the handlers registered for its `receiver`. With no handler, or if every
handler declines, the bridge logs the receiver, type, sequence number and body size (tag
`ShmBridgeWatch`, never values) and drops it, so Health+ times out as before. Other paths are
logged and dropped.

Plugging a feature in. Register one `WatchMessageHandler` per envelope `receiver` in
`ShealthWatch.registerHandlers()`:

```java
dispatcher.register("<receiver>", (WatchEnvelope request, WatchReplier replier) -> {
    // request.type, request.sequence, request.body (decoded text)
    return replier.reply("{\"result\":\"success\"}");  // true = handled
});
```

`replier.reply(body)` sends a RESPONSE with the request's `sequence_num` and `type`, sender and
receiver swapped, `source_node` = our `device_id` and `destination_node` = the Health+ package,
through `WATCH_IN` on `/samsung_health/wearable_message`; `reply(type, body)` overrides the type.
Handlers run on the link worker thread: keep them short. The `destination_node` follows this
document's example and the request's `source_node` is not echoed; both are unverified on a device.

### Debug commands

Shell only (`DUMP` permission); logs under tag `ShmBridgeWatch`:

```
am broadcast --user 0 -n shminterop.shmbridge.phone/.CommsDebugReceiver \
    -a shminterop.shmbridge.DEBUG_SEND --es path watch-register   # send the capability now
am broadcast --user 0 -n shminterop.shmbridge.phone/.CommsDebugReceiver \
    -a shminterop.shmbridge.DEBUG_SEND --es path watch-status     # ids, MAC known or not, last send, sync state
```

`watch-status` never prints the MAC. It ends with the sync state: `sync pending=<rows waiting>
cached_coaches=<coaches with known ids> last_action=<...> last_result=<result token of the phone's
last answer> last_error=<...>` (counts and tokens only, no ids or values). Host tests: `shm-bridge/phone/test/run-tests.sh`
(`WatchLinkTest`).

### Running coach

`RunningCoachHandler` is registered for the receiver `com.samsung.tizengear.app.shealth.sport`
(the watch app's name; the package rename patches match exact strings and do not touch it). Health+
sends from `com.samsung.mobile.app.shealth.sport`; the body is JSON with `command` and
`message_type` (Gson writes the enum name, upper case; the handler compares case-insensitively).

- `command=update`, `message_type=SKIP_LEVEL_TEST`: Health+ waits for a RESPONSE (same envelope
  `type` as the request) whose body is the JSON text
  `{"coachId":<echoed>,"message":"skip_level_test","result":"success"}`. Health+ parses it into a
  map and, on `SUCCESS_REQUEST` with these values, skips the level test. The handler sends
  exactly this.
- `command=start`, `message_type=REMOTE_CONTROL` (body also has `exercise_type`, `coachId`,
  `level`, `sessionNum`, `survey_record`): fire-and-forget, Health+ passes no callback. The handler
  consumes it, logs the command and sequence number only, and sends nothing.
- Any other command or message type is declined and dropped as before.

After a session the watch pushes a `PeriodizationTrainingResponseMessage` (`refresh` or `update`)
as a new REQUEST to the phone; the bridge does not send it.

### Data sync

Health+ keeps the watch's data in step with a "2-way common sync". After the Running coach skip it
starts one (`ota.g()`, an EXERCISE sync); without answers the log shows
`[ERROR | SYNC_DATA] ... Error : 1` and the "Plan de entrenamiento" screen spins forever, because
it waits for a `periodization_training_result` row of the init-test schedule. `WatchSyncHandler` is
registered for the receiver `com.samsung.tizengear.app.shealth.wearable.syncmanager` (type `DATA`).

Protocol (read from Health+ 7.2.0.045, bodies are wrapped objects `{"SYNC_REQUEST":[...]}` /
`{"SYNC_RESPONSE":[...]}`, plain text because `message_version` is 5.03):

1. The phone sends two REQUESTs, each with its own sequence number and a 120 s timer: action
   `REQUEST_DATA` ("send me your data") and action `SYNC_DATA` (its own two-way tables).
2. Each needs a RESPONSE with the same sequence number and the body
   `{"SYNC_RESPONSE":[{"device_info":[{"device":"Galaxy Watch","device_type":10032,"version":4.51,"last_sync_time":<ms>}]},{"message_info":[{"action":"<same>","result":"SUCCESS"}]}]}`.
3. The phone only finishes the sync when the watch's own `SYNC_DATA` has arrived too. The watch
   sends it as a REQUEST (`message=REQUEST`, `type=DATA`, sender the tizengear sync manager,
   receiver `com.samsung.android.app.shealth.wearable.syncmanager`, `device="10032"`,
   `source_node` = our `device_id`). Its body is the two header objects (`device_info` with
   `start_time`, `end_time`, `last_sync_time` and `is_last_chunk:true`; `message_info` with
   action `SYNC_DATA`) followed by one object per data type with the rows. The phone answers with
   a RESPONSE (same sequence number) whose `result` is `SUCCESS`, `VALIDATION_ERROR`,
   `UNKNOWN_ERROR`, `OOBE_ERROR` or `PARSING_ERROR`, and may list `unknown_data`.

What the bridge does:

- Acks every phone REQUEST whose action is `REQUEST_DATA` or `SYNC_DATA` (any other action, and
  any body it cannot read, is declined and dropped as before).
- The capability lists the schedule table in `request_data_manifest` and `2way_data` (below)
  so the phone's `SYNC_DATA` carries them. From each schedule row the bridge reads
  `coach_id` and the `schedule` blob (plain JSON text) `initLevelTest.{programId,scheduleId}` and
  keeps them per coach (the newest `update_time` wins) in the bridge preferences (`sync_cache`),
  so they survive restarts. The program table is not requested (its rows are not used and made the
  phone's `SYNC_DATA` large).
- When the Running coach skip is answered, `RunningCoachHandler` tells the sync handler, which queues
  one `periodization_training_result` row for that `coachId` (kept in the preferences as
  `sync_pending`; at most 20 rows, one per coach). Columns and types: `datauuid`,
  `deviceuuid` (first 10 characters of Base64(MD5(`device_id`))), `pkg_name`, `create_time`,
  `update_time`, `start_time`, `end_time` (all the skip time, ms), `create_sh_ver` and
  `modify_sh_ver` (long, 1), `time_offset` (the device's zone offset, ms), `coach_id`,
  `program_id`, `schedule_id`, `exercise_result_uuid` (fresh UUID), `status` (integer 2 = SKIP,
  the app's enum ordinal), `level_test_result` (string `{"currentLevel":L,"nextLevel":L}`, L = the
  skip request's `level`) and `additional` (string `{}`). Numbers are JSON numbers and the two JSON
  columns are strings, because a wrong type aborts the whole batch on the phone.
- After acking a phone `SYNC_DATA` it sends its own `SYNC_DATA` REQUEST, always with
  `is_last_chunk=true`: the pending rows whose ids are known and that are not already waiting for an
  answer, or only the two header objects (the "nothing to deliver" close) when there are none. A
  row without ids stays queued and goes out on a later phone `SYNC_DATA` that brings them.
  The close goes out only in a two-way sync (a `REQUEST_DATA` followed by its `SYNC_DATA`). A
  bare `SYNC_DATA` is a one-way sync (`SYNC_DATA_FOR_ONE_WAY` inside Health+, for example the
  `WEIGHT_MANAGEMENT` sync that `CalorieDataSyncReceiver` asks for after each calorie refresh). It
  gets pending rows when there are any, but never the empty close. Health+ ends a watch-initiated
  `SYNC_DATA` with a plain `DATA_UPDATED` broadcast. That broadcast refreshes the thermic effect
  of food, the refresh asks for another one-way sync, and the close then ran a loop of about three
  syncs per second.
  Sequence numbers come from the bridge's own counter, starting at 1,000,000 and kept in the
  preferences (`sync_seq`), so they never collide with the phone's small counter.
- The phone's RESPONSE to that REQUEST arrives at the same receiver with `message=RESPONSE`; the
  handler branches on it. On `SUCCESS` the delivered rows are removed; on any other result they
  stay queued and the result token and the `unknown_data` count are logged (and shown by
  `watch-status`). A request with no answer stops blocking its rows after 120 s.
- Logs carry sequence numbers, actions, result tokens and counts only; ids, coach ids and row values
  are never logged.

Capability additions (top-level keys next to `protocol_version`; `protocol_version` 4.51,
`device_type` 10032, `message_version` 5.03 and `data_sync_support` stay as they were):

```json
"request_data_manifest": {"com.samsung.shealth.exercise.periodization_training_schedule": {"duration": 30}},
"2way_data": {"com.samsung.shealth.exercise.periodization_training_schedule": {"duration": 30}}
```

Inferred, not yet confirmed on a device:

- Health+ reads each `request_data_manifest` value as a JSON object with an int `duration`
  (days; seen on the device: a string value throws inside its marking-table thread, the manifest list
  stays empty and every sync fails with `Error : 1`). Only the keys of `2way_data` are read. Check the
  size of the phone's `SYNC_DATA` request: with the tables it should now carry rows.
- The exact shape of the phone's pushed schedule row (the `schedule` column as plain JSON text with
  `initLevelTest`), and that the `schedule` blob arrives uncompressed.
- `pkg_name`: `WatchSyncHandler.PKG_NAME` is `com.sec.android.app.shealth` (the owner named in the
  manifests); the renamed Health+ may expect its own package. One constant to change.
- `create_sh_ver` / `modify_sh_ver` = 1, `start_time` = `end_time` = the skip time, a level of 1
  when the skip carried none, `additional` = `{}` (whether the planner dereferences it for a SKIP row).
- That the empty close ends the sync without any data object, that the phone's inserts notify the
  planner's observers, and a re-send with the same `datauuid` after an error (behaviour not traced).
- The phone's throttle (`UNKNOWN_ERROR`) and "blocked just after boot" checks can refuse the rows;
  the row then stays queued and goes out with the next sync.

## Known limits

- The data sync only delivers the Running coach SKIP result row; the bridge has no other watch data
  to push through it (health records go over the existing health forwarder). Whether the skip then
  completes the "Plan de entrenamiento" screen depends on the inferred values listed under
  "Data sync".
- The Running coach test passes the watch gate and skipping the level test works, but starting a
  session does nothing on the watch: the bridge has no workout runner, and it never pushes the
  post-session message. Every other request/response feature is not handled yet (every message
  is logged and dropped), and disconnect reporting (the bridge never tells Health+ that
  the watch went away; the registered device stays connected until Health+ restarts or the
  capability is not repeated).
- The watch must be bonded (paired) to the phone over Bluetooth in Android, and
  `bluetooth_address` must be its real MAC: the bonded-device filters in Health+ drop a device whose
  address is not bonded. The bridge learns the MAC from the first RFCOMM link, so the watch must
  have linked at least once before anything registers.
- The Health+ setup (OOBE) must be completed: before that Health+ answers every message with an
  initialisation error.
- The emulated node is not a Wear OS node, so Health+ cannot discover it: the bridge has to send the
  capability itself (triggers above). Whether the periodic repeat is needed, and whether it is
  harmless on a live device, is to be checked on a device.
- Health+ may keep the real stock Health app next to it; this link does not touch that app.
