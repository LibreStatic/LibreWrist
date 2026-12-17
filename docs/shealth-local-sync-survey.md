# Local sync survey: feeding Health+ from the watch without the Samsung cloud

Note: this survey analysed Samsung Health 7.00.6.011; the implementation targets 7.2.0.045 (see [shealth-local-sync.md](shealth-local-sync.md)).

Status: **survey only** (no catalogue patterns, no code, no commits, nothing installed).
Build: phone Samsung Health 7.00.6.011 (`$WORK_DIR/shealth-survey/`: per-dex jadx
`java-perdex/classes{,2..8}/sources`, lossless apktool smali `smali/`, `res/`);
watch SH 7.00.0.131 (`$WORK_DIR/shealth-watch-survey/decoded/`).
Nothing from the APKs is in the repo; class/method names and short signatures only.

Settled facts reused, not re-derived (see
[shealth-local-sync-handoff.md](shealth-local-sync-handoff.md)): the trusted-peer pins
(watch `wear-trusted-peer-packages = com.sec.android.app.shealth:9741a0f3…`, phone pins
watch cert `9CA5170F…` at `res/AndroidManifest.xml:228`); re-signed phone SH reads 0 from
the watch (`[CHECK DEVICE] size 0`); a watch SH build is NO-GO (loses SSENSOR);
`service_capability_list` gates already forced on by `shealth-capability-gates`;
cloud identity is `client_id`-based, package/signature-agnostic.

## Q1. Health Connect route

### Q1a. Health+ reads from Health Connect (HSP sync)

Yes. The Health Connect sync lives behind the internal name **HSP**. Entry gates
(`DataChangeReceiver.java:82-85,78-81,86-90`): skipped when the HC app is not installed
(`rdg.a()` → log `Health connect app is NOT installed`), when the China flavor is active
(`fs90.u()`), or for child accounts (`j9v.A0()`).

- **Read engine**: changelog tokens. `gg5.smali:3969` logs `getChangesOrTokenFromHsp`;
  `b27.java:437-479` fetches a sync token on first run (`b27.i()` via `jeg.g(dc4)`),
  otherwise deltas (`b27.b(vph,token)` via `getChanges`); tokens persisted via `tq10`
  (`b27.java:473`).
- **Read type set**: `neg.java:180-183` (`neg.i()`) lists eight mappers (blood
  pressure, blood glucose, nutrition, oxygen saturation, weight, sleep, heart rate and
  exercise via `ju9`), plus `tv00` steps via `neg.b()` (`neg.java:46-49`); `gg5.smali` `cond_6f` expands
  exercise into distance, VO2 max, calories, power, speed and heart rate records;
  `cond_75` expands weight into height, body fat and basal metabolic rate. HC record
  identities (`qqd.smali` pairs): distance, VO2 max, total calories, power, speed,
  heart rate, weight, height, body fat, basal metabolic rate, sleep, oxygen saturation,
  blood glucose, blood pressure, nutrition, exercise, steps. 34 read permissions plus
  write via `nu5.D` (`nu5.smali:613,10861`).
- **Scheduling**: `DataChangeReceiver.java:46,105-110` — export worker
  (`hsp.datasync.write`, `DataSyncToHspWorkManager`) daily, import worker
  (`hsp.datasync`, `DataSyncFromHspWorkManager`) every 7 days; per-datatype debounce via
  `HSP-HspAlarmManager` (`qdg.smali:14`); triggers include dashboard launch, permission
  change and full-sync actions (`DataChangeReceiver.java:196-206`).
- **Import landing**: standard store. `b27.smali:4818-4844` builds an `InsertRequest`
  (`rpd.p`), `:4916` logs `Success to insert data to SH`, `:3011` logs
  `inserted successfully in SH` — tracker UIs reading `com.samsung.health.*` consume
  imported rows generically. Attribution stamps `hsp_id` + `shealth_id` +
  `shealth_data_type` + `pkg_name` + source device into SH rows
  (`rpd.smali:727-745`); the HC-side data origin package is preserved
  (platform origin builder in `dqs.smali` `h0`/`f0`).
- **Consent UI**: `HealthConnectActivity.smali` (settings → connected devices →
  health connect) requests the permission set through the HC app
  `com.google.android.apps.healthdata` (`:82-88`), with first-sync and
  permission-change wiring.

### Q1b. Stock SH writes watch-synced data to Health Connect

Yes, via `HSP-HspHealthDataHelper` (`jeg.smali`: `insertHealthRecords`,
`deleteHealthRecords`, `aggregateHealthRecords`) and the `hod.java:63-102`
`insertRecords`/`updateRecords` path (`j6r.I(fst)`), with `dod.java:110-136`
holding `HealthConnectManager` + executor (`readRecords`/`deleteRecords`).

- **Triggers** (`DataChangeReceiver.java:138-183,244`): row insert/update broadcasts for
  blood pressure, glucose, weight, SpO2, sleep, heart rate, nutrition and the
  pedometer day summary feed delayed export; exercise completion broadcasts feed `b27.n`;
  deletes route to `deleteHealthDataToHsp` (`n17`). Export runs in 500-record batches
  (`b27.java:204-254`).
- **Granularity**: heart rate is **binned** (`HeartRateBinningData.java`:
  start/end + avg/min/max); steps come from `pedometer_day_summary` daily totals
  (`neg.b` `tv00`); sleep includes stages (`b27.smali:5173`
  `insertAllSleepStageToSH`, `rpd.java:32` sleep-stage delete,
  `b27.java:404-434` sleep-stage reconciliation).
- **Loop guard**: the `com.samsung.shealth.hsp.references` table maps
  `hsp_id` ↔ `shealth_id` (`rpd.smali:1160-1200`); known rows go through
  `updateRecords` (`b27.java:381-385` `b27.n`) and import advances change tokens —
  no loop **within one app**. Across stock vs Health+ there is **no dedup**: different
  data-origin packages. Export filters `pkg_name=com.sec.android.app.shealth`
  (`rpd.smali:213-219`).
- **Consumers vs ignorers**: imported rows land in the standard datatype tables, so
  generic trackers (steps, HR, sleep, BP, SpO2, weight, nutrition, exercise) consume
  them. Features gated on the watch `service_capability_list` (vitals overlay `xvx`,
  training load `t950`, fitness `xao`, per
  [patches.md](patches.md) `shealth-capability-gates`) or on a live watch node
  (heart health, BP trend, hearing) ignore non-watch sources unless the gate is
  forced or the node is present.

### Q1c. Verdicts

- **(A) stock SH → HC → Health+: go with a caveat.** This is a fully local path: it
  does not need the Samsung cloud at all. Stock exports watch-synced rows (subject to
  the open check below on whether watch rows carry the exported `pkg_name`); Health+
  imports them as ordinary rows. Duplicate origins across the two apps are possible
  but harmless (see Q6). Its value is precisely that it keeps working with cloud
  sync off — the cloud-off experiment in Open experiments is what proves it.
- **(B) our watch app → phone HC → Health+: go, but not S.** Health Connect lives
  on the phone, not the watch: our watch app cannot write HC records directly. Watch
  data must first cross the bridge RFCOMM link to our phone-side bridge app, which
  holds the HC permissions and writes the records (steps, HR, sleep, SpO2, exercise)
  that Health+ then imports. That is watch collection + RFCOMM transport + a new
  phone-side HC writer, so the effort is M, not S.
- **Common ceiling of (A) and (B).** Both routes end at the same Health+ HC import,
  so both inherit its limits: import is scheduled every 7 days
  (`DataSyncFromHspWorkManager`, Q1a), only the Q1a read types are imported (blood
  pressure, glucose, nutrition, SpO2, weight/height/body fat/BMR, sleep with stages,
  heart rate, steps, exercise with distance/VO2 max/calories/power/speed), and
  nothing else arrives — no stress, no HRV, no skin temperature and no Energy Score
  (`vitality_score` is not an HC read type). Features needing those inputs (Q4)
  cannot be lit by either HC route, however the records are produced.

## Q2. Where watch sync enters phone SH

- **Listeners** (`res/AndroidManifest.xml:3872-3882`): `WearOsListenerService`
  (`:remote`, exported) filters data-changed on `samsung_health/wearable_message/
  wearable_to_mobile` + `samsung_health/capability/wearable_to_mobile`,
  message-received + channel events on path prefix `/samsung_health/`, and capability
  changes on wear. Capability literal `samsung_health_wearable_interaction_protocol`
  (`tf80.smali:619`); allow-list binds both SH packages to it
  (`res/values/arrays.xml` `android_wear_capabilities`,
  `res/values/strings.xml:331` `allow_list_data`).
- **Node routing** (`tf80.java:167-238`): drops capabilities with a foreign name,
  disconnects all on empty node sets, and per node checks nearby state plus stored
  capability with a version-latch route (re-request `n()` vs register `f()`).
- **Message path** (`WearOsListenerService.smali:a() L27-113`, `onMessageReceived`
  `L978-1061`, `onDataChanged` `L650-879`, `onChannelOpened` `L374-468`): per-message
  gate requires a connected node with GMS API support, else capability refresh
  (`tf80.c`); messages arrive as UTF-8 strings, data items carry `data_payload_key` /
  `data_asset_key` / `data_time_key` keys (assets via `dwc.a getFdForAsset`), channels
  deliver one buffered line then close.
- **Dispatch** (`connectivity/b.java:58-152`): `/samsung_health/wearable_message` →
  JSON object → `WearableMessageData` → `message/a.i`;
  `/samsung_health/capability` → `rf80.a`; restricted paths → `qiu`/`jiu` and
  `rf80.b`; anything else is invalid.
- **Framing**: pure JSON UTF-8, **no protobuf** on this path
  (`WearableMessageData.java:88-113`, `WearableMessageHeader.java`: keys message,
  sequence number, sender, receiver, version, source/destination node, device, body).
  Protocol ≥ 5.03 enforces `destination_node == SHEALTH_PACKAGENAME`, with node lookup,
  a 10 MB drop cap, request/response/error fan-out and gzip+Base64 bodies
  (`message/a.java:228-352`, `cm80.java:40-66`, `yo80.java:61-79`); older peers use
  the legacy `dm80` device-type path. Compression is gzip + Base64, negotiated per
  node (`xg80.java:165-171`: version 5.03, support flags, gzip, size 10000).
- **Send path** (`pf80.java:27-70`, `dwc.java:110-122`): default `MessageClient`
  UTF-8 send; `ChannelClient` only when the message-client flag is off or payloads
  reach ~90 KB; `DataClient` only for asset payloads.
- **Capability handshake** (`WearableDeviceCapability.java:117-151`,
  `xg80.java:37-79`, `ne7.java:226-251`, `rf80.java:20-98`, `tf80.java:288-300`):
  phone advertises a ~25-key blob (protocol 4.51, build version, tracker features,
  config, compression, sync address); receiver persists it
  (`on80.w0`/`v0` → `dp_wearable_deviceCapability_`), answers capability requests,
  latches the response (`dp_wearable_requestCapability_`, version `L0`), stops the
  2-minute watchdog (`tf80.g`) and emits connection/register JSON
  (`register_status 12`) to observers.
- **"Live connected"**: the exposed node list (`qcn.java:58-127`: self + registered
  + stored-capability nodes) with connection-status broadcasts gated on OOBE done;
  the `[CHECK DEVICE]` register monitor (`km80.smali:627,684`) reflects this list
  (empty for re-signed builds).
- **App-level authentication**: none found on incoming GMS payloads — no
  token/signature/crypto verification. Trust is the GMS trusted-peer pairing plus
  stored-capability registration. The 5-certificate `checkSignature` checks
  (`WearableMessageLibBroadcastManager.smali:108-110`,
  `WearableMessageLibSignatureCheckerLib.java:19-67`, `ql80.java:47-54`) guard only
  local legacy/Tizen-era broadcasts, not GMS traffic. Registration is further shaped
  by the `SupportDeviceForWearOs` Watch4…Watch9 allowlist (`:90-310`,
  registration use only per the phone survey) and the internal `setPackage`
  self-addressing fan-out (`message/a.smali`, `connectivity/b.smali:365,367`).

## Q3. Internal data store

- **Provider surface** (`res/AndroidManifest.xml`): provider
  `com.sec.android.app.shealth.datastore` (`:remote`, `exported=false`) plus
  `HealthService` actions `IHealthDataStore` + `IPrivilegedHealth`.
- **Row identity** (`HealthConstants$Common.java:5-10`, `HealthData.java:137-138,
  205-207`): every row carries `deviceuuid`, `pkg_name`, `datauuid`, `create_time`,
  `update_time`; source device is one parcelled string field (`mDeviceUuid`).
- **Device registry** (`DeviceProfileConstants.java`, `DeviceProfileExt` block):
  `deviceuuid`, `device_type`, `capability` (blob), `manufacturer`, `model`,
  `pkg_name`, `step_source_group`.
- **Single write API**: `WearableUnificationDataSetter.java:199-204`
  `insertOrUpdateData` builds `InsertRequest.Builder.setDataType(<table>)` +
  `addHealthData`, then `PrivilegedDataResolver.insertOrUpdate(req,false).await()`;
  bulk watch sync funnels through the same call (`WearableDataBaseSetter.java:163`,
  `:311` `insertBulkData` → `insertOrUpdate().await()`). **Entry point for Health+:
  in-process `PrivilegedDataResolver.insertOrUpdate` with
  `setSourceDevice(<registered watch deviceuuid>)`; precondition is a
  `DeviceManager.registerDevice` row in `device_profile` so the uuid resolves.**
  Watch rows are attributed by sender uuid (`:660-685`: `setSourceDevice` from payload
  uuid with sender fallback + `last_modifying_device`).
- **Synced tables** (`WearableDataProviderConstants$TwoWayDataTable.java` — note: the
  inner-class file, not a top-level `TwoWayDataTable.java`): respiratory rate, skin
  temperature, movement, antioxidant, vitality score, mean arterial pressure,
  vascular-load raw data, training load (+daily, +goal), heart health score,
  vitals daily, blood pressure trends. **Type catalogue** (`HealthConstants.java`,
  `classes6`): ~48 `com.samsung.health.*` types (heart rate, sleep, sleep stage,
  step count, oxygen saturation, electrocardiogram, blood pressure, …) plus
  `com.samsung.shealth.*` (health document, step daily trend).
- **Feature keying on device/source**: vitality tile reads the `device_profile` row
  for the uuid and parses `tracker_feature/vitality_score hrv_support`
  (`c370.java:42-88` `isDeviceSupportVitality`); sleep vitals overlay resolves the
  per-sleep device list (`SleepDataRepository.java:1425`
  `getSleepTrackDeviceList`, smali `:8710+`).

## Q4. Feature → input matrix

Legend: **raw** = HTS or Health Services supply directly; **derivable** = we compute
it (algorithm named); **Samsung-only** = sensorhub/vendor output we cannot reproduce.

| Feature | Data types + capability flags | Phone vs watch compute | Supply |
|---|---|---|---|
| Sleep stages / score / coaching | `sleep`, `sleep_stage`, `sleep_data`, `sleep_goal`; `program.sleep_coaching` + server doc id; per-sleep vitals device check (`xvx.K0`) | Bedtime window phone-side (`OptimalBedtimeData`); score from sessions; missions two-way via `tracker_feature.common_program_sync` | Derivable: actigraphy staging (Cole-Kripke/Sadeh on accel + HRV staging, needs validation); raw accel + HR via HTS; coaching content is server |
| Energy Score | `vitality_score`; needs `tracker_feature.vitality_score hrv_support` or `vitality_show_tile_without_capabilities`, latched prefs | Hybrid: gate watch-advertised, score phone-side (`VitalityDataGenerateWorker`) | Derivable: RMSSD + sleep debt + activity-load model; server coaching via `api.samsungknowledge.com` |
| Vitals | `vitals.daily`; `service_capability_list ∋ tracker.vitals` (`xvx.J0`) + adult account + per-sleep device check | Phone-computed from synced history | Derivable once the service list is forced (`shealth-capability-gates`); raw inputs as above |
| Stress | `com.samsung.shealth.stress` (+ `stress.binning_data`); no watch8 gate found | Watch-precomputed, phone displays | Derivable: RMSSD-based stress index from PPG/heart-rate intervals; own pipeline + write path still open |
| Steps / activity | `pedometer_step_count`, `pedometer_day_summary`; no gate | Watch-counted, synced | Raw: Health Services steps + HTS accelerometer (peak-detection step counting derivable) |
| Exercise | `com.samsung.health.exercise`; auto-recognition capability keys only | Watch-recorded | Raw: Health Services exercise; auto-recognition Samsung-only |
| Heart rate | `com.samsung.health.heart_rate.*`; no gate | Watch-measured | Raw: HTS heart rate / PPG green |
| SpO2 | `com.samsung.health.oxygen_saturation.*`; no gate | Watch-measured | Raw HTS SpO2 / PPG red+IR; ratio-of-ratios curve needs per-device validation (SHM-side adapter precedent in `watch-mod`) |
| Skin temperature | Type string unconfirmed (only `cycle.daily_temperature` seen for cycle tracking) | Watch-measured | Raw: HTS skin temperature (continuous); phone display mapping open |
| Heart health score | `tracker.heart_health_score` behind `Common_watch8_trackers` (`HServiceFactory.smali:1650`); needs live watch node | Watch/vendor-side | Samsung-only |
| BP trend | `blood_pressure_trends`, `mean_arterial_pressure`; behind `Common_watch8_trackers`; needs calibrated BP | Watch/vendor-side (sensorhub) | Samsung-only |
| Vascular load / antioxidant | Registration on (`Common_watch8_trackers` default true); VL visibility additionally non-US account; sensorhub probe `0x45` / glycation capability | Measurement runs in the watch app | Samsung-only on GW5P (hardware no-go: `initVascularLoadSensorCapability available=false`) |
| Training load / fitness index | `training_load` registered unconditionally (display check `t950` forced by gates); `physical_fitness_score` + server PFI content | Phone-computable from synced exercise/HR | Derivable: TRIMP-style cardio-load sum; supply via synced history |
| AI brief / Healix | `SemFloatingFeature` platform gate (OS-level) + server LLMs | Server | Samsung-only |

Watch-side gate chain for reference (`shealth-watch-survey.md:31-48`): sensorhub probe
`0x45` → pref `sensor_map_support` (`mg7.smali:2983`, sole writer) → advertised
capability (`a47.smali:38`) → `rue.a()` availability (`rue.smali:57-73`); HTS raw
supply (`docs/health-tracking-protocol.md:180-189,228-230`): heart rate, ECG, PPG
variants, accelerometer, SpO2, BIA, sweat loss, skin temperature (continuous),
EDA; flush allowed for accel, PPG, HR, skin-temp, EDA.

## Q5. Watch-impersonation route cost

Assume our own watch app (not a re-signed watch SH, so the SSENSOR loss does not
apply) speaks the SH protocol to Health+, Health+ trusts our app's package and
certificate instead of `9CA5170F…`, and our app declares Health+ as its trusted
peer.

### Message inventory and complexity

The wire format is small; the surface is the per-tracker payloads behind it.

- **GMS paths (4)**: `connectivity/b.java:58-101` (`b.a`) dispatches only
  `/samsung_health/wearable_message` → `message/a.i(WearableMessageData)`,
  `/samsung_health/capability` → `rf80.a` (case 1), `/samsung_health/restricted_message`
  → `qiu`/`jiu`, and `/samsung_health/restricted_capability` → `rf80.a` (case 0);
  anything else is logged `invalid` and dropped. DataClient assets and
  ChannelClient lines funnel into the same `b.a`
  (`WearOsListenerService.java:146-232`: `onDataChanged`, `onChannelOpened`,
  `onMessageReceived`).
- **Envelope (4 values + 2 legacy)**: `WearableMessageLibConstants.java:34-40`
  (`MESSAGE_TYPE`: `REQUEST`, `RESPONSE`, `ERROR`,
  `com.samsung.tizengear.shealth.REMOTE_REQUEST`/`REMOTE_RESPONSE`), plus the
  literal `REQUEST_ONLY` handled at `message/a.java:316,334`. The header `type`
  field is only `MESSAGE` or `DATA` (`message/a.java:140,160`); `DATA` is
  accepted only for receiver `com.samsung.android.app.shealth.wearable.syncmanager`
  (`message/a.java:180-183`). The JSON envelope itself is 10 keys
  (`WearableMessageData.java:40-58` `getJsonObject`: message, sequence_num,
  sender, receiver, version, source_node, destination_node, device, type, body),
  with the body an opaque string per receiver — so each tracker that registers a
  receiver string adds one payload dialect, dispatched by receiver + sequence
  number (`cm80.java:122-160` `h`). The manifest declares 26 wearable-related
  receivers (`res/AndroidManifest.xml`: e.g. `WearableSyncReceiver`,
  `WearableDataRequestMessageReceiver`, `ProgramWearableMessageReceiver`, plus
  per-tracker `AntioxidantWearableReceiver`, `HeartRateWearableSyncReceiver`,
  `TrackerWaterWearableSyncReceiver`, …); a minimal impersonator needs only the
  capability exchange, the syncmanager `DATA` path, and the trackers it wants to
  feed — not all 26.
- **Framing limits**: protocol ≥ 5.03 requires
  `destination_node == SHEALTH_PACKAGENAME`, drops bodies over a 10 MB cap
  (`message/a.java:257-312`), and gzip+Base64-decodes the body per the node's
  `wearable_message.message_compression` flag (`cm80.java:40-66`); sends chunk
  listener delivery at 200 KB (`message/a.java:806-811,907-930`, `o`/`m`) and
  switch from MessageClient to ChannelClient at ~90 KB (`pf80.java:61-70`).

### What registration must emulate

- **Capability blob (24 keys)**: `WearableDeviceCapability.java:22` (`B`) lists
  `protocol_version`, `shealth_version`, `model_name`, `model_number`,
  `device_id`, `device_type`, `device_manufacturer`, `device_feature`,
  `binning`, `gear_health_version`, `protocol_feature`, `2way_data`,
  `compression`, `device_category`, `sync_address`, `tracker_feature`,
  `config`, `data_sync_support`, `wearable_message`, `bluetooth_name`,
  `capability`, `wearable_health_version`, `request_data_manifest`,
  `ble_profiles`; parsing requires every present key to parse and latches
  negotiated versions `min(4.51, peer)` / `min(5.03, peer)`
  (`WearableDeviceCapability.java:354-377` `h`). The phone's own advertised
  subset is built at `WearableDeviceCapability.java:117-151` (`a`), with the
  `tracker_feature` sub-blob (~28 keys: `common_program_sync`, `sport`,
  `sleep_message`, `pedometer_sync`, `antioxidant`, `heart_health_feature`,
  `vascular_load_feature`, `bp_trend_feature`, `vitals_feature`, …) at
  `xg80.java:37-79` (`a`) and scalar sub-blobs (`compression=gzip`,
  `wearable_message={message_version:5.03, message_size:10000}`,
  `sync_address={common_sync:…syncmanager}`) at `xg80.java:136-204` (`f`).
  Our watch app must send the mirror image: a `REQUEST_CAPABILITY` (or answer
  the phone's) JSON with a stable `device_id`, a `model_name` on the allowlist
  (below), and a `tracker_feature` advertising only the trackers it can feed.
- **Handshake sequence**: GMS capability change for
  `samsung_health_wearable_interaction_protocol` → per nearby node, if no stored
  capability, `tf80.n(nodeId, true)` sends the phone blob
  (`tf80.java:167-248` `j`, `:288-300` `n`); the peer's reply is persisted as
  `dp_wearable_deviceCapability_<id>` / keyed by `device_id`
  (`rf80.java:20-58`: `on80.w0`/`v0`), the 2-minute watchdog is stopped
  (`tf80.java:250-266` `k`), and `deviceRegister` emits
  `{property:register, register_status:12, model_name}` to observers
  (`tf80.java:144-157` `f`). "Live connected" is that registered set plus
  connection-status broadcasts (`tf80.java:268-286` `l`/`m`); the
  `[CHECK DEVICE]` list reads the same registry, which is why re-signed builds
  show size 0.
- **Model allowlist**: `WearOsNodeStatusHelper$SupportDeviceForWearOs.java:8-22`
  enumerates `Galaxy Watch4` … `Galaxy Watch9 Ultra2` model-name strings;
  registration-shaped flows consult it, so the impersonator should advertise
  e.g. `Galaxy Watch5 Pro` rather than a novel model string.
- **`service_capability_list`**: not part of the wearable blob — it is derived
  phone-side from the model-capability JSON's
  `tracker_feature.common_feature.supported_service_list` and persisted as a
  string set (`ham.java:392-437`), then read by the tile gates (`t950.java:275`,
  `xvx`). An impersonator therefore cannot light vitals/training-load tiles by
  blob keys alone; Health+ needs either the model-capability entry for the
  emulated model or the existing `shealth-capability-gates` patch
  (`docs/patches.md` § Samsung Health #8).

### Is GMS Wearable required, or could RFCOMM carry the same payloads?

Payloads are transport-agnostic JSON (`WearableMessageData(JSONObject)`), but
every Health+ entry point is GMS-bound, so stock Health+ cannot take them over
the bridge:

- The only listener is a GMS `WearableListenerService`
  (`WearOsListenerService.java:43`, manifest `:remote` service with
  `DATA_CHANGED`/`MESSAGE_RECEIVED` filters on `/samsung_health/…`), and its
  per-message gate requires a connected node whose connectivity type is
  `WITH_GOOGLE_WEARABLE_API`, else it refreshes GMS capability and drops the
  message (`WearOsListenerService.java:47-60` `a`).
- Node lookup is likewise GMS/health-connectivity typed: `message/a.i` resolves
  the source through `qcn.b.b(sourceNode)` and rejects nodes that do not report
  wearable-message support (`cm80.java:84-105` `e`/`f`); sends go through
  `Wearable.getCapabilityClient`/`getNodeClient` (`tf80.java:122-132,288-300`)
  and `pf80`'s MessageClient/ChannelClient choice.
- A patched Health+ could feed the same JSON into `connectivity/b.a` or
  `message/a.i` from an RFCOMM receiver, but it would also have to synthesise
  the `Node`/capability registry entries those methods consult and bypass the
  `WearOsListenerService.a` connected-node gate — i.e. a new in-app transport
  patch, not a configuration change. Size is not the blocker: the bridge frame
  cap is 64 KB (`docs/architecture.md:68`) against a negotiated
  `message_size` of 10000 (KB) and a 10 MB drop cap, so large sync bodies would
  need the bridge to chunk or the payloads kept under 64 KB per frame.

### Patch sites in Health+

- **Manifest pin**: `res/AndroidManifest.xml:228`
  `wear-trusted-peer-packages = com.samsung.android.wear.shealth:9CA5170F…` →
  our watch app's package + certificate digest (the mirror declaration lives
  in our watch app's own manifest, not in Health+). This is the same meta-data
  the SHM flow rewrites with `shm-wear-trusted-peers` (`docs/patches.md`).
- **Self-addressing constant**: `WearableMessageLibConstants.java:7`
  `SHEALTH_PACKAGENAME = "com.sec.android.app.shealth"` — already rewritten to
  the renamed package by `shealth-rename-code` (`docs/patches.md` #6); it is
  the `destination_node` check (`message/a.java:260`), the broadcast
  `setPackage` fan-out (`message/a.java:177`, `connectivity/b.java:140-141`)
  and the syncmanager receiver check, so no impersonation-specific change is
  needed beyond keeping that rewrite consistent.
- **Legacy signature checks (only if legacy broadcasts are used)**:
  `WearableMessageLibSignatureCheckerLib.java:19-67` (`checkSignature`, 5
  embedded Samsung certificates) via `WearableMessageLibBroadcastManager` —
  these guard local Tizen-era broadcasts, not GMS traffic (Q2), so the GMS
  route does not need them patched.
- **No app-level auth to patch on the GMS path**: incoming GMS payloads carry
  no token/signature verification (Q2); trust is exactly the trusted-peer pin
  plus the stored-capability registration above.

## Q6. Coexistence

- **Dedup key**: per-table `_datauuid` alone, gated by `_update__time` — not a natural
  key (no time window, `deviceuuid` or `pkg_name`). Local writes:
  `GenericDatabaseManager.java:163-207` (`insertOrThrow`, on
  `SQLiteConstraintException` update `WHERE _update__time < ? AND _datauuid = ?`; zero
  rows updated means ignored). `InsertOrUpdateRequestTask.java:62-68` routes
  `PrivilegedDataResolver.insertOrUpdate` into that path. Cloud writes use the same
  key: `DataUpdater.java:77-89` (`insertWithOnConflict(CONFLICT_IGNORE)`, then the same
  time-gated update; null time/uuid is ignored), stamping `sync_status=1` and
  `last_modifying_device` (`DataUpdater.java:100-124`, called from
  `SCloudResponseParser.java:29-31`); deletes are keyed likewise by `_datauuid`
  (`DataUpdater.java:57-75`). The exact DDL `UNIQUE(_datauuid)` definition was not
  located; uniqueness is inferred from the constraint handling in both writers.
- **Local injection plus cloud download**: duplicates **yes, if injected with a fresh
  uuid**. `HealthData.java:31-37,51` mints a random uuid per record and
  `HealthDataProcessor.java:616-618` copies it into `_datauuid`, so a local row that
  overlaps a cloud row in time and type but carries a new `_datauuid` never collides
  and a second row coexists. Reusing the cloud row's exact `_datauuid` merges instead:
  only a strictly newer `_update__time` updates, equal or older is ignored. Whether the
  server preserves `_datauuid` for a row first uploaded from a local injection was not
  traced; if it mints a new one, its later download duplicates by the same mechanism.
- **Per-type download limiting**: yes at code level. `ServerSyncControl.java:416-424`
  `downloadData(List<String> manifestList, …)`, `:477-479` `quickDataSync(List)`,
  `:501-504` `requestForcefulDownsync(List)` and `:523-526` `syncData(String manifest)`
  scope sync to selected manifest datatypes; `SyncHelper.java:~696-741` aborts on an
  empty manifest set. There is no `adb`/`am` invocation for this internal API; open
  experiment 7 therefore stays a code-level (test-harness) check, not a shell command.
  All Q6 conclusions are static-code only; no device test was run.

## Routes compared

| Route | Verdict | Features unlocked | Effort | Main risks | Patch sites |
|---|---|---|---|---|---|
| (A) stock SH → HC → Health+ | **Go** (with watch-row export + cloud-off checks open) | Everything stock exports, locally and without the cloud: HR (binned), sleep+stages, SpO2, BP, glucose, weight, exercise+calories/distance/speed/power, steps (daily totals), nutrition. Ceiling: no stress, HRV, skin temperature or Energy Score (see Q1c) | S (no patches; settings + consent flow only) | Duplicate origins across apps; binned HR and daily-total steps lose resolution; import cadence 7 days; China/child-account exclusion | None (uses `HealthConnectActivity` consent UI) |
| (B) our watch app → bridge → phone HC → Health+ | **Go** | Same generic consumers as above for whatever the phone bridge writes: steps, HR, sleep, SpO2, exercise, weight. Same ceiling as (A): no stress, HRV, skin temperature or Energy Score | M (watch collection + RFCOMM transport + phone-side HC writer with HC permissions; no Health+ patch) | Health Connect is phone-side, so the watch cannot write it directly — data must cross the bridge first; same resolution limits if we mirror binned/daily shapes; full-rate samples depend on HC quotas; no watch-gated tiles without gate patches | None in Health+ (bridge phone app takes the HC permissions) |
| (C) direct injection into Health+ store | **Unknown** (plausible, unproven in-process callability) | Potentially all table-driven features incl. per-device-gated tiles (vitality, vitals, training load) if uuid + capability rows are right | M (entry point + `registerDevice` row + per-type testing) | Binder/permission checks in `HealthService`/`DataRequestAdapter`; `:remote` vs main process; `insertOrUpdate` conflict semantics; pkg-name stamping; duplicates with cloud download (Q6) | Patched-in entry calling `PrivilegedDataResolver.insertOrUpdate`; `DeviceManager.registerDevice`; `shealth-capability-gates` for tile flags |
| (D) watch impersonation (our watch app speaks SH protocol) | **No-go** (feasible but not recommended) | Listed-device tiles only; genuine vascular load / antioxidant / BP-trend / heart-health stay Samsung-only (sensorhub) | M–L (registration emulation + GMS companion + Health+ pin/check patches + per-type sync) | 4 GMS paths, 4+2 envelope values, 26 manifest wearable receivers (only capability + syncmanager + chosen trackers needed, Q5); capability-blob/model/allowlist emulation; GMS trusted-peer pin both directions; only raw-derived data our app can compute | `wear-trusted-peer-packages` pin (`res/AndroidManifest.xml:228`), `SHEALTH_PACKAGENAME` + `setPackage` fan-out, legacy `checkSignature` only for Tizen-era broadcasts, tracker-feature gates (`ye80`, `ns70`/`c370`), register monitor `km80` |

**Recommendation**: try **route (A) first**. It is the only zero-work route that is
already fully local — stock SH syncs the watch, exports to phone Health Connect, and
Health+ imports it — so if the cloud-off experiment below passes, Health+ keeps
receiving watch data with the Samsung cloud out of the loop, including derived data
(sleep stages) that we cannot compute ourselves. Add **route (B)** only for
raw-derived data that (A) does not deliver, accepting that it costs M (watch
collection + bridge RFCOMM + a phone-side HC writer, because Health Connect is a
phone API) and that both HC routes share the same ceiling: 7-day import cadence, the
Q1a type list only, and no stress, HRV, skin temperature or Energy Score. Prefer both
over (D): impersonation costs M–L and still cannot produce genuine sensorhub outputs.
Pursue (C) only if the HC ceiling (types, binned HR, daily steps, cadence) proves
insufficient, since its in-process callability and conflict semantics are still
unverified.

## Verified vs not verified

Static-reading only (no device check behind any of these):

- HSP read/write paths, type sets, batching, attribution columns, reference-table loop
  guard, Health Connect permission list (decoded `res/AndroidManifest.xml` itself was
  read and is cited extensively elsewhere).
- GMS listener paths, JSON framing, capability blob keys, version latches, send-path
  thresholds, absence of app-level auth on GMS payloads.
- Q5 impersonation inventory (4 GMS paths, envelope values, 26 manifest wearable
  receivers, 24-key capability blob, model allowlist, RFCOMM-entry-point absence):
  static reading only; no impersonator was built or paired.
- Store write funnel, device-profile columns, two-way table contents, vitality/sleep
  device gates.
- Matrix rows: type strings, gate flags, phone-vs-watch compute split; skin-temperature
  base type string unconfirmed; stress base type assumed from asset name; FeatureGroup
  default-true taken from the earlier survey; `VitalityDataGenerateWorker` /
  `OptimalBedtimeData` bodies not reopened (`classes8` defeats jadx).
- Dedup semantics: `_datauuid` merge vs extra-row behavior read from
  `GenericDatabaseManager`/`InsertOrUpdateRequestTask`/`QueryBuilderUtil` and
  `DataUpdater.java:57-124`; static only, no device duplicate test was run, and the
  exact DDL `UNIQUE(_datauuid)` definition was not located.
- Registration key optionality (~25 phone blob keys, ~20 watch blob fields),
  `model_service_capability.json` asset not found in 7.00.6.011 (service list is a
  runtime pref string-set), no-RFCOMM-listener claim by inference (no exhaustive
  watch-tree socket scan).

Device-checked (earlier, reused): trusted-peer pins both directions; re-signed phone
reads 0 from the watch with an empty `[CHECK DEVICE]` list; watch hardware no-go for
vascular load / antioxidant on GW5P; cloud identity signature-agnostic; sign-in stall
was a flaky Custom-Tab redirect on the stock app.

## Open experiments (owner-run; read-only unless stated)

All read-only unless marked **[write]** — writes are described only, left for the owner.

1. **Watch-row export check** (read-only): trigger a watch sync, then watch the export
   tags (no data written by the observer):
   `adb logcat -s HSP-HspHealthDataHelper '*' | grep -Ei 'insertHealthRecords|insertOrUpdateDataToHsp'`
   and confirm whether rows with watch `deviceuuid` reach `insertHealthRecords`.
2. **Health+ import wiring** (read-only): open Health+ settings → connected devices →
   Health Connect, then `adb logcat -s HSP | grep -Ei 'getChangesOrTokenFromHsp|inserted successfully in SH|Success to insert data to SH'`.
3. **Live node + registration** (read-only):
   `adb shell dumpsys activity service com.google.android.gms/.wearable.service.WearableService | grep -Ei 'samsung_health|capability'`
   on stock pairing; compare against Health+ pairing (`[CHECK DEVICE]` logs,
   `km80` size/null lines).
4. **Payload sizing for the bridge question** (read-only): `adb logcat | grep -Ei 'wearable_message|message_size|compression'` during a sync; compare largest
   payload against the 64 KB bridge frame cap (`docs/architecture.md:26-31`).
5. **[write] HC write→import loop check**: our watch app writes one test step batch to
   Health Connect on a test setup; observe Health+ import logs and the references
   table for a self-loop or duplicate origin row. Needs owner approval; never on the
   owner's daily devices.
6. **[write] Injection + cloud-download duplicate check**: on a test account, inject
   one row with a fresh uuid (overlapping time range) via the route-(C) entry point,
   run cloud sync (`ServerSyncControl.syncData` manifest-scoped), and compare per-type
   row counts before/after; repeat with the cloud row's `_datauuid` to confirm the
   update path merges.
7. **[write] Per-type download scoping**: on a test account, call
   `ServerSyncControl.downloadData` with a selected manifest list only and compare
   per-datatype row counts; confirms code-level per-type download limiting.
8. **[write — settings only, owner-run] Route (A) with the cloud off**: in the
   *stock* Samsung Health on the phone, turn Samsung Cloud sync off (account →
   Samsung Cloud → sync off; do not sign out, do not `pm clear`), keep Health
   Connect sharing enabled in both stock SH and Health+, then use the watch
   normally for a day. Afterwards check that new watch data still reaches
   Health+: `adb logcat -s HSP-HspHealthDataHelper '*' | grep -Ei 'insertHealthRecords'`
   on the stock side and
   `adb logcat -s HSP | grep -Ei 'getChangesOrTokenFromHsp|inserted successfully in SH'`
   for the Health+ import, and compare the newest sleep/HR timestamps in both
   apps. If Health+ keeps updating with cloud sync off, route (A) is proven as
   the no-cloud path; if it stalls, the export or import secretly depends on
   cloud sync and (A) drops to unknown. Re-enable cloud sync afterwards if
   desired. Note the 7-day import cadence (Q1c ceiling) when timing the check —
   allow one import cycle or trigger Health+ from its dashboard first.

## Explicitly not done

- No catalogue patterns, no code changes, no builds, no installs, no device writes.
- No per-tracker source-ranking details (e.g. Sleep UI device filter, steps priority
  vs watch).
- No watch-side sender implementation survey (out of scope; re-signed watch is
  settled NO-GO).
- Gaps carried forward: on-disk DDL/table-name identity, `pkg_name` stamping
  enforcement, `parseHealthData` sender-uuid fallback variable, per-setting download
  toggles in resources, and whether the server preserves `_datauuid` on upload of a
  locally injected row.
