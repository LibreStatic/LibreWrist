# Local watch → Health+ sync (route C)

Health+ (`${PKG_PREFIX}.shealth`, our patched copy of phone Samsung Health, target 7.2.0.045) gets
watch health data over our own link, with no Samsung cloud, no Health Connect and no stock Samsung
Health app:

```
watch bridge (HealthCollector: own sensors) --RFCOMM /__bridge__/health/*--> phone bridge
  (HealthStore: minute epochs, derivation: steps, heart rate, sleep sessions + stages)
  --ordered broadcast, signature permission--> Health+ LinkReceiver (injected, shm-bridge/shealth-link)
  --bundled Samsung Health SDK (in-process)--> Health+ internal store
```

Workouts (GPS, heart rate, distance) are recorded on the watch by a separate component, see
[workouts.md](workouts.md).

The features that need a *connected* watch (as opposed to this data route) use a second link, where the
bridge emulates a registered watch: [shealth-watch-link.md](shealth-watch-link.md).

Background and the route comparison are in `docs/shealth-local-sync-survey.md`. The in-process
insert was proven on the owner's Razr (a `com.samsung.health.heart_rate` row attributed to a
registered companion device shows in the Vitals tab).

## Why our own sensors

Samsung's derived outputs (sleep staging, stress, energy score inputs) run in the watch sensorhub
behind `com.samsung.permission.SSENSOR`, and the watch Samsung Health app does not write to the
watch's Health Connect. The watch exposes what we need through public sensors (SM-R920, API 36,
`dumpsys sensorservice`):

| Sensor | Type | Permission | Notes |
|---|---|---|---|
| Samsung Step Counter | `TYPE_STEP_COUNTER` (19), on-change, non-wakeup, FIFO 600 | `ACTIVITY_RECOGNITION` | cumulative since boot |
| Samsung HR Batch Sensor | `TYPE_HEART_RATE` (21), wake-up, 1 Hz, FIFO 600 | `health.READ_HEART_RATE` | wake-up: its batches wake the CPU |
| LSM6DSV Accelerometer | `TYPE_ACCELEROMETER` (1), non-wakeup, 6.25–100 Hz, FIFO 300 | none | 48 s of FIFO at 6.25 Hz |
| Samsung Offbody Detector | `TYPE_LOW_LATENCY_OFFBODY_DETECT` (34), wake-up, on-change | none | 1.0 on wrist, 0.0 off |

Sleep staging is ours: actigraphy plus heart rate, computed on the phone (`SleepStager`). It is a
heuristic, not Samsung's model. The document and the UI wording must not present it as clinical.

## Watch: collection

`HealthCollectorService` (watch bridge, foreground service type `health`) runs only while the
phone has enabled the health capability (see the protocol below). It keeps collecting while the
phone is out of range. Two modes keep the battery cost low:

- **ACTIVE** (default): step counter always on (`maxReportLatency` 5 min); heart rate sampled for a
  60 s window every 10 min (wake-up HR sensor, then unregistered); accelerometer off.
- **REST**: entered after 20 consecutive minutes with no steps while on the wrist; left on the
  first minute with ≥ 20 steps, or when the watch is taken off. Heart rate runs continuously
  with `maxReportLatency` 30 s, and the accelerometer runs at 6.25 Hz with `maxReportLatency`
  30 s. The HR batches wake the CPU every 30 s, which also drains the accelerometer FIFO
  (48 s deep) before it overflows; on each HR batch the service calls `flush()` on the
  accelerometer listener.

Everything is aggregated into **minute epochs** (pure Java `EpochAggregator`), keyed by the
wall-clock minute (`floor(unixMillis / 60000)`), converted from the sensor event timestamp
(`elapsedRealtimeNanos` base). Per epoch:

| Field | Meaning |
|---|---|
| `m` | unix minute (`floor(ms / 60000)`) |
| `s` | steps in the minute (step counter delta, attributed to the minute of the later event; a counter reset — value lower than the previous one — starts a new baseline) |
| `h` | mean heart rate × 10 (int), 0 when no valid sample |
| `hn`, `hl`, `hh` | sample count, min, max (bpm, int) |
| `a` | activity count: sum over samples of `max(0, |‖a‖ − 9.80665| − 0.05)` in m/s², × 1000, int; −1 when the accelerometer was off for that minute |
| `w` | 1 on wrist, 0 off wrist, −1 unknown |

HR samples with value ≤ 0, > 250, or accuracy `SENSOR_STATUS_NO_CONTACT` / `UNRELIABLE` are
dropped. An epoch is **sealed** once its minute is more than 2 minutes in the past and no
buffered sensor batch can still add to it (after a flush).

A 5-minute tick (and every heart-rate batch in REST, at most every 30 s) seals epochs and feeds the
mode decision (`RestModeTracker`); minutes without any data produce no epoch except while the
accelerometer runs (REST), where every minute is reported. Sealed epochs are written to the outbox
at most 5 minutes after sealing; the aggregator state (step baseline) is saved only once nothing
sealed is left in memory, so a killed process loses at most 5 minutes of heart rate and activity,
never steps. In REST the
step counter uses a 30 s report latency too, so a walk is noticed quickly. Samples that arrive for an
already sealed minute are attributed to the oldest unsealed minute.

Sealed epochs go to the **outbox** (pure Java `HealthOutbox`, files under
`filesDir/health/outbox/`): every 5 minutes the sealed epochs are written as one batch file `<seq>.json` with a monotonically increasing `seq` (persisted). Sending (which wakes the phone) happens every 15 minutes and on
mode change. Batches whose newest minute is older
than 7 days are deleted unsent. At most 240 epochs per batch (one frame stays well under 64 KB).

## Protocol (`/__bridge__/health/*`, capability `health`)

The bridge link uses protocol v2 with `LinkPolicy` (`shm-bridge/common`): each direction has a
closed path table and a path passes only when its capability is in the effective caps (both
sides' `hello` `caps` intersected). Both bridges always advertise the `health` capability; the
phone's on/off decision travels only in `health/config`.

| Direction | Path | Capability |
|---|---|---|
| phone → watch | `health/config` | `health` |
| phone → watch | `health/ack` | `health` |
| watch → phone | `health/epochs` | `health` |

All bodies are JSON, as in the rest of `/__bridge__/`.

- **phone → watch `health/config`** `{"on": true|false}`. Sent by the phone in its state messages
  on every watch hello (also when the switch is off, so the watch stops collecting), `on` = the
  health channel is enabled on the phone **and** Health+ with the link receiver is installed. The
  watch persists the flag and starts or stops `HealthCollectorService`. The watch never decides
  this by itself.
- **watch → phone `health/epochs`** `{"v": 1, "seq": N, "e": [[m, s, h, hn, hl, hh, a, w], ...]}`.
  Sent for every unacknowledged batch, oldest first, one frame per batch: on `health/config`
  `on`, after sealing a new batch while linked, and on session open. At most 8 batches in flight;
  the rest wait for acks. `PhoneGate` admits `health/epochs` as an operation; `HealthSync`
  validates and stores the body.
- **phone → watch `health/ack`** `{"seq": N}`. Sent after the batch is committed to the phone's
  store. The watch deletes batch `N` (and every older batch). A duplicate batch is acknowledged
  again and stored idempotently (epochs are upserted by minute).

## Phone: store, derivation and forwarding

`HealthStore` (SQLite in the phone bridge, `health.db`): table `epoch` (primary key `m`, the
fields above, upsert), table `sent` (`key` text primary key, `ts`) for records already accepted by
Health+. Epochs and `sent` rows older than 30 days are pruned.

After each stored batch (debounced to at most once a minute), `HealthSync` (via `HealthRecords`) derives records
from the stored epochs and forwards those whose key is not in `sent`. The catch-up range is the
last 8 days before the newest stored epoch (`CATCHUP_MIN`, the 7 days the watch outbox keeps
unsent batches plus 1 day of margin), clamped to the oldest stored minute and read in one range
query; `sent` prevents resending what was already accepted:

- **Heart rate**: one record per 10-minute block that has HR samples (aggregate of its minutes),
  key `hr:<block start minute>`. A block is forwarded once all of its minutes are stored or it is
  more than 30 minutes old.
- **Steps**: one record per 10-minute block with steps > 0, key `steps:<block start minute>`, same
  completeness rule.
- **Sleep**: `SleepStager` runs over 36 h windows whose ends step back from `newest + 1` by 24 h
  (`end_k = newest + 1 - k * 24 h`, `start_k = end_k - 36 h`, last window clamped at the range
  start), so a session appears whole in at least one window. Sessions within 30 minutes of a window
  start are skipped in that window; the records from all windows are merged, deduplicated by key
  `sleep:<session start minute>`. A session is final when it ended at least 30 minutes before the
  newest stored epoch. Its stages go in the same record.

The record fields map to the Samsung Health data types in `ShealthMapping` (see the Health+ writer
section). Forwarding is an **ordered broadcast** to
`${PKG_PREFIX}.shealth` with action `${PKG_PREFIX}.shmbridge.shealth.IN`, permission
`${PKG_PREFIX}.shmbridge.permission.SHEALTH_LINK`, extra `records` (JSON array, ≤ 200 records per
broadcast). The receiver answers with result code 1 and result data = JSON array of the accepted
keys; the phone writes them to `sent`. No answer (Health+ missing, killed, timeout) = retry on the
next pipeline run.

## Sleep staging (`SleepStager`, pure Java)

Input: minute epochs. Output: sessions `{start, end, stages: [{start, end, stage}]}` with stage ∈
AWAKE, LIGHT, DEEP, REM.

1. **Sleep/wake per minute.** A minute is *wake* if `s > 0`, `w == 0`, or the weighted activity
   score `D = Σ_{k=-4..2} W_k · a_{t+k}` (Cole–Kripke style window, weights
   `[0.04, 0.04, 0.20, 0.30, 1.00, 0.30, 0.20]` for k = −4..2 applied to the activity counts in
   units of the per-night median of non-zero counts) is ≥ 1. Minutes with `a == −1` (accelerometer
   off) are *wake* unless they lie between two sleep minutes less than 10 minutes apart.
2. **Sessions.** Sleep minutes are merged across wake gaps < 20 minutes. A session must last ≥ 60
   minutes (naps of ≥ 30 minutes between 10:00 and 20:00 local time are kept too). Start = first
   sleep minute, end = last sleep minute + 1.
3. **Stages** inside a session, in 5-minute windows, using the session's heart rate: median `M`,
   25th percentile `P25`, and per window the mean HR `hw` and the standard deviation of minute
   means `sw`.
   - AWAKE: ≥ 2 wake minutes in the window.
   - DEEP: `hw ≤ P25`, `sw` in the lowest third of the session, activity 0 in the window, and the
     window in the first 60 % of the session.
   - REM: `hw ≥ M`, `sw` in the highest third, activity ≤ 1 minute non-zero, at least 60 minutes
     after the session start.
   - LIGHT: everything else. Without HR in the window: LIGHT (or AWAKE by rule 1).
   - Smoothing: segments shorter than 10 minutes (DEEP, REM) or 5 minutes (AWAKE) take the stage
     of the longer neighbour; then adjacent equal stages are merged.
   - Caps: DEEP ≤ 25 % and REM ≤ 30 % of the session; above the cap, the weakest windows (closest
     to the thresholds) turn LIGHT.

Implementation choices the rules above leave open: the activity median is taken over all non-zero
counts of the input; minutes with no epoch count like `a == -1`; percentiles use linear
interpolation; windows are 5 minutes from the session start (the last may be shorter) and need 2
minutes with heart rate to be staged DEEP/REM; "activity" in a window means minutes with `a > 0`;
a nap (30–59 min) is kept when it starts and ends between 10:00 and 20:00 local time; the weakest
windows for the caps are those with the smallest combined bpm margin to their thresholds. HR and
steps records span from the block start to the last minute with data + 1. Sleep sessions starting
within 30 minutes of a 36 h window start are skipped in that window (a truncated start would
change the key); the windows overlap (24 h step), so the session appears whole in another one.
Collection is on by default on the phone (`--ez health false` via `CommsDebugReceiver` path
`config` turns it off, stored as `health_off` in prefs); the `health` capability is always
advertised and `health/config` is true only while Health+ with the link receiver is installed.

## Health+ writer (`LinkReceiver`, injected)

Generic and dumb: `LinkReceiver` + `RecordWriter` (`shm-bridge/shealth-link`) take the record list,
write each row through the bundled Samsung Health SDK (public `HealthDataResolver`, connected from
inside Health+, so the store treats the caller as the owner app: the owner check is a package-name
compare plus same uid) attributed to the companion device registered with the seed
`shminterop.shmbridge.watch` (manufacturer `Samsung`, group companion), and report the accepted
keys. The receiver is exported with the signature permission above, declared by both Health+
(catalogue `shealth-link-components`) and the phone bridge manifest, so the install order does
not matter. The patcher bundles the receiver as injection `shealth-link`
(`owncode/injections/shealth-link.dex`, built by `buildShealthLinkDex` in
`patcher-app/app/own-code.gradle.kts`; `shm-bridge/shealth-link/build-shealth-link.sh` does the
same for `scripts/build_shealth.sh`) and grants the watch bridge the health permissions
(catalogue `grant.why.health_watch`).

All Samsung knowledge lives in the phone bridge (`ShealthMapping`). Wire format: a JSON array of
`{key, analyze?, rows: [{t, u, k?, l, f, i, s}]}` with `t` = data type, `u` = datauuid, and long /
float / int / string fields. Health+ accepts a plain property name only in the data type that
declares it; a type that imports another (`pedometer_step_count` imports
`com.samsung.health.step_count`) takes the inherited properties as `<declaring type>.<name>`,
in reads, filters and inserts alike, as the app's own code does. Such rows use the qualified
names and carry the datauuid property name in `k` (default `datauuid`). Datauuids are name-based (`UUID.nameUUIDFromBytes("shmbridge/<key>/<row>")`)
and set on `HealthData` by reflection (`mUuid`, no public setter), so a resent record maps to the
same rows: the writer reads which uuids already exist, inserts the rest, and accepts the key once
every row is stored.

| Record | Rows |
|---|---|
| heart rate (10-min block) | one `com.samsung.health.heart_rate`: `start_time`, `end_time`, `time_offset`, `heart_rate` (mean), `min`, `max`, `heart_beat_count` (= samples) |
| steps (10-min block) | one `com.samsung.shealth.tracker.pedometer_step_count` per minute with steps (inherited `start_time`, `end_time`, `time_offset`, `count`, `distance`, `calorie` qualified with `com.samsung.health.step_count.`): `end_time = start + 59999`, `version_code` 4, `count` = `walk_step`, `run_step` 0, `duration` (500 ms per step, ≤ 60 s), `distance` (0.7 m per step) and `calorie` (0.04 kcal per step) are estimates |
| sleep session | one `com.samsung.health.sleep` (times only) + one `com.samsung.health.sleep_stage` per stage span: `stage` 40001 awake / 40002 light / 40003 deep / 40004 rem, `sleep_id` = the sleep row's datauuid |

After the inserts:

- **Sleep** (`analyze: sleep`, rows newly inserted): the writer calls the app's own scheduler
  (obfuscated `ne10.e(Context, wearableUuid)`, pinned by the catalogue pattern
  `shealth-link-symbols`), which enqueues `SleepAnalysisWorker`. The worker picks sessions of that
  device from the last 31 days with no score, runs the bundled `libsleepscore` over the stages,
  writes the score and its factors, and broadcasts the sleep-updated event, exactly as for a
  Samsung watch whose data arrives over Galaxy Wearable. (On the phone, Samsung's own sync only
  calls it for one device type, so a plain insert never gets a score.)
- **Steps** (`analyze: steps`): the Steps tab reads `pedometer_step_count` rows of devices it
  classifies as a watch; any non-phone device whose manufacturer is `Samsung` with step rows
  qualifies once the app has refreshed its source list (about 200 ms after the first row of a
  new device). One second after the insert the writer starts `PedometerCombinedDataIntentService`
  with `UPDATE_EDITABLE_COMBINED_DATA` (day summaries of the last 29 days), or, when a background
  service start is not allowed, sends `WEBSYNC_DATA_UPDATED` to the running `PedometerService`
  (its receiver manager `ygq`; the scheduler, the service and `ygq` are pinned by the catalogue
  pattern `shealth-link-symbols`). Per
  minute, the day summary keeps the larger of the phone's and the watch's counts (the phone wins
  ties), so minutes the phone counted itself are not added twice.
- **Heart rate**: nothing to do; the Vitals views read the rows directly.

## Battery and privacy

- No frame is sent more often than every 15 minutes for health data (the batch period); acks ride
  the same wake.
- Logs carry counts, sequence numbers and minutes only — never values.
- Health data never leaves the two devices through our code. Rows inserted into Health+ are
  marked for upload like any other row, so they reach the Samsung cloud only if the owner turns on
  Health+ cloud sync.
