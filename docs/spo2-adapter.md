# SpO2Adapter — sleep (apnea) SpO2 on a re-signed watch SHM

`shminterop.spo2.SpO2Adapter` answers every use of the sleep SpO2 sensor (type 0x31 = 49,
`SLEEP_WATCH_SPO2`) in the patched watch SHM. A re-signed SHM cannot use that sensor through
`SemSensorManager` (privileged), so the patch (`watch-spo2-sensor-adapter`, see
[patches.md](patches.md) row 7e) intercepts the calls in the sensor wrapper `sa2` and the adapter
answers them from raw red/IR PPG delivered by the Health Tracking Service (our clean-room client
`shminterop.hsdk`, [health-tracking-protocol.md](health-tracking-protocol.md) 4.4). This document
records the decisions that [spo2-calibration.md](spo2-calibration.md) 7.3 left open.

## 1. What is intercepted

| Wrapper call | Adapter entry | Behaviour |
|---|---|---|
| `sa2.c` registerListener | `register(listener, 49)` | remember the listener, return true |
| `sa2.d` setAttribute | `setAttribute(listener, 49, attribute)` | parse the command, always return true |
| `sa2.e` / `WatchOverrides.unregisterListener` | `unregister(listener, 49)` | forget the listener; if it is the recording listener, stop the PPG tracker |

`sa2.a` (isAvailable) stays forced to true by `WatchOverrides.sensorAvailability`; `sa2.b`
(isFeatureSupported) has a result that is only logged.

The command is read from `attribute.getAttribute(49)`: a Bundle with `cmd` (an `EnumSet` of the
vendor `Cmd` enum, read by `name()`), `startTimestamp` / `endTimestamp` (epoch ms, GET_DATA),
`versionType` (GET_VERSION) and `mode` (SET_OPERATION_MODE, an `OperationMode` enum). The
adapter never throws and returns true for unknown commands too. Events are always delivered to
the listener passed to that `setAttribute` call, asynchronously on a daemon thread. The vendor
enums are looked up by class and constant name through reflection.

## 2. Decisions (spec 7.3)

1. **Injection contract**: the sa2 hooks above; events are `SemSleepWatchSpO2SensorEvent(49, Bundle)`.
2. **Per-second policy**: the windowed ratio-of-ratios of [spo2-calibration.md](spo2-calibration.md)
   2.1, re-run at every wall-clock second over the trailing 8 s (see 3).
3. **V1 only.** `versionMap` holds key 1 only (never key 2), so SHM selects the V1 evaluator, which
   needs per-second values only. `dcRatioList` / `accPowerList` are sent as `short[]` zeros of the
   chunk length (V1 ignores them, V2 null-checks them); their real encoding is undefined
   (spo2-calibration 4.4), so no values are invented.
4. **No resampling.** The estimator works in wall-clock seconds on the HTS stream as delivered;
   window and filter lengths are counted in samples at the nominal rate of the tracker in use
   (25 Hz for `PPG_CONTINUOUS`, 100 Hz for `PPG_ON_DEMAND`; the 90 ms smoothing average is 2 or 9
   samples). R is a ratio of two channels filtered identically, so a small deviation of the true
   rate only stretches the window slightly. Identical filtering does not make the two rates give
   the same R when red and IR differ in frequency content (the smoothing average passes more of
   it at 25 Hz); that the two trackers give the same SpO2 on real data is not verified yet.
5. **Bundle filling** (the rules the SHM consumers `ua`, `yb`/`zb`, `ac` enforce):
   - VERSION: `data_type` = `DataType.VERSION`, `version_type` = the requested `VersionType`,
     `version` = `int[3]` (calculation 1.11.1, signal check 1.0.0), `versionMap` = `{1: version}`.
   - NORMAL: `secFullSize` = size of the whole answer, `secSize` = chunk length, `secRemainCount` =
     entries still to come after this chunk, `secSpO2List` (int[]), `secTimeList` (long[] epoch ms),
     `dcRatioList` / `accPowerList` zeros. The consumer completes when the accumulated count equals
     `secFullSize` exactly.
   - EMPTY: `data_type` only, for an empty or invalid window (`end <= start`).
   - GET_DATA is a dense 1 Hz grid, one entry per second from floor(start) to floor(end), both
     included, value 0 (invalid second) where nothing was recorded, at most 86400 entries
     (start-anchored), in chunks of at most 600 entries delivered sequentially, the first at once
     (SHM waits 5 s for the first event). A VERSION event is never sent to the monitoring listener.
   - The V1 evaluation needs at least 3600 per-second values (1 h) or the night is ignored, and at
     least 10800 for a sufficient result. Values are 0 (invalid) or 70..100.

## 3. Estimator

`shminterop.spo2.Spo2Estimator` (pure Java, streaming) per sample (timestamp, red, IR, ok):

- DC = trailing mean of the last round(1.5 fs) samples per channel; AC = (x - DC) smoothed by a
  9-sample trailing mean.
- At every whole-second boundary of the sample timestamps, over the trailing 8 s window:
  R = (std(AC_red) / mean(red)) / (std(AC_ir) / mean(ir)).
- Gates (a failure yields 0): all samples of the window have both channel statuses normal;
  Pearson(AC_red, AC_ir) >= 0.7; IR perfusion 100 std(AC_ir) / mean(ir) within [0.02, 20];
  R within [0.08, 1.84].
- SpO2 = (int) clamp(109.6912003 - 20.3647995 R - 2.1715099812 R^2, 70, 100).
- Warm-up: nothing is emitted until the 8 s window is full. A gap of more than 2 s resets the
  filters. fs is a fixed nominal 100 (samples per second), output is bucketed by the wall-clock
  second of the timestamps (the reference script emits every round(fs) samples instead; the two
  differ only in which window ends where).

It reproduces the reference `per_second` of the validation script. On the on-wrist session
`s173708` both give a median of 98 % (stock one-shot result: 97 %).

### Channel orientation (`SWAP_RED_IR = true`)

On the owner's SM-R920 (ADI sensor path, see spo2-calibration 7.1) the channel the Health Tracking
Service labels IR behaves as red and vice versa. As labelled, R is about 1.75 at a stock-measured
97 %, a value no physiology explains; swapped, R is about 0.52, which maps to 98 %. Evidence: the
on-wrist dataset of 20 s probes (`GREEN,RED,IR` at ~100 Hz, each followed by the stock one-shot
result). The adapter therefore feeds the labelled-IR channel as red and the labelled-red channel as
IR, behind the named constant `SpO2Adapter.SWAP_RED_IR`. The median R is logged once a minute
(tag `SpO2Adapter`, `stats:` lines, which also print the current `swap` value) so a wrong
orientation is visible in logcat.

`SWAP_RED_IR` is only the default. Each recording checks it on its own: the adapter collects the
ratio R of the first 120 seconds for which the estimator reports a finite value (also seconds
that failed a gate and got 0). If the median is above 1.2 the orientation is wrong (a wrong
orientation gives about 1 / R_true, 1.75 against 0.52 on the SM-R920; 1.2 would be about 82 %
SpO2 sustained at rest, which is not physiological), so the adapter flips it, starts a fresh
estimator and logs `orientation: median R <x> over 120 s, swapping red/IR (swap=<new>)`. The
choice is written to `<filesDir>/shminterop-spo2/orientation` (`swap=true` or `swap=false`) and is
the starting orientation of later nights (`SWAP_RED_IR` when the file is missing or unreadable).
The decision is taken at most once per recording; with a median of 1.2 or less it logs
`orientation: median R <x>, keeping swap=<cur>` and writes nothing. Seconds already stored are not
rewritten.

## 4. Recording

SET_OPERATION_MODE starts a PPG tracker (channels `RED` and `IR` only) tied to the calling listener
and feeds the estimator; the per-second values go to an in-memory store.

Tracker type. The adapter asks for `PPG_CONTINUOUS` and falls back to `PPG_ON_DEMAND` when the
service does not list it. `PPG_CONTINUOUS` is sampled by the sensor hub at 25 Hz and delivered in
one callback of 200 data points about every 8 s, each point with its own timestamp (40 ms apart)
and the value layout of `PPG_ON_DEMAND` (health-tracking-protocol 4.4), so the CPU can suspend
between callbacks (see Battery below). The estimator is built for the rate of the tracker that
armed; the journal line `tracker armed PPG_CONTINUOUS 25 Hz` names it. The last seconds before a
stop (up to one batch, 8 s) are still in the hub and are not part of the answer. If the first 600
samples (three batches, 24 s) of a `PPG_CONTINUOUS` recording carry no red and IR counts (a watch
whose continuous tracker lacks these channels), the adapter notes it and re-arms on
`PPG_ON_DEMAND` for the rest of that recording; the next recording tries `PPG_CONTINUOUS` again.
A batch that arrives before the tracker reports itself armed is already fed at the armed rate.

A watchdog (5 s tick) re-arms the tracker if no batch arrived for 15 s while recording (30 s on
`PPG_CONTINUOUS`). Its timer does not run while the CPU is suspended, so on `PPG_CONTINUOUS` the
tick comes when the watch is next awake and a silent tracker is noticed later than on
`PPG_ON_DEMAND`. While the
service answers `SDK_POLICY_ERROR` (Health Platform developer mode off on the watch; a re-arm cannot
succeed until that is fixed) the re-arm backs off instead: 30 s after the first consecutive policy
error, doubling per further one (60 s, 120 s, ...) up to 15 min. A PPG batch, or a recording
start or stop, ends the streak. `PERMISSION_ERROR` does not back off. The store is
appended to `<filesDir>/shminterop-spo2/night.bin` (fixed 9-byte records: big-endian long second
in epoch ms + one value byte, no header), flushed at least every 60 s and on stop, so a process
restart mid-night does not lose the night. Unregistering the recording listener stops the tracker
but keeps the data for the GET_DATA that follows.

A new SET_OPERATION_MODE clears the store and the file, with one refinement: if the newest stored
second is less than 6 hours old (`RESUME_MS`) the night is resumed instead. GET_DATA only returns
seconds inside the requested window, so keeping older seconds never pollutes an answer; clearing
only bounds the file, and a new night always starts more than 6 h after the last recorded second
of the previous one. A brief awakening (AWAKE, GET_DATA, unregister, then SLEEPING again) therefore
keeps the earlier part of the night. BP measurements take the sensor over meanwhile (see
*Sharing the PPG tracker with blood pressure* below).

Battery: the red and IR LEDs run all night while recording. What differs between the two tracker
types is the CPU. `PPG_ON_DEMAND` makes one binder call per sample (100 per second) and the sensor
hub driver holds its kernel wake lock (`ssp_wake_lock`) for as long as it streams, so the watch
never suspends. `PPG_CONTINUOUS` wakes it for one call every 8 s. Measured on a Galaxy Watch8
(SM-L320, One UI 8 Watch), worn, screen off, 120 s per run, two runs each, with a test client of
the service (issue #27):

| Tracker | CPU awake | `ssp_wake_lock` held | Callbacks | Data points |
|---|---|---|---|---|
| `PPG_ON_DEMAND` | 120 s of 120 s | 120 s | about 11980 | about 11980 |
| `PPG_CONTINUOUS` | 7 s and 10 s of 120 s | 5 s and 7 s | 15 | 3000 |

A whole night on `PPG_ON_DEMAND` on that watch drew about 73 mA and held `ssp_wake_lock` for 3 h
21 min of a 3 h 23 min recording, which emptied the battery. Both trackers gave the same red and
IR levels on the wrist.

End of the night (issue #13). The recorder's `unregister` does not reliably come: SHM recreates
`ApneaMonitoringService` (and with it its `cc` sensor controller and `bc` listener) for each sleep
state it handles, so on AWAKE the new instance unregisters its own listener, which never registered,
and the listener that owns the recording stays registered (observed with the test driver: SLEEPING
registered `bc@f7859b7`, AWAKE unregistered `bc@ac5f061`). The LEDs then stayed on for hours.
Therefore any GET_DATA stops the recording, whichever listener sends it: SHM sends it only to
evaluate a finished sleep segment, and a later SLEEPING registers again and resumes the same night
(see above). The data stays stored for that answer and later ones.

Safety bounds. The watchdog tick also stops the recording (through the normal `stopRecording`) when:

- the night is longer than 12 hours (`MAX_NIGHT_MS`), measured from the oldest stored second so a
  process restart does not reset the clock (from the recording start while the store is empty); or
- no listener has owned the recording for 10 minutes (`ORPHAN_MS`): it was auto-resumed and not
  adopted, or the adopter gave the role up on GET_VERSION.

### Wake lock

While recording the adapter has a `PARTIAL_WAKE_LOCK` (tag `shminterop:spo2`, not reference
counted), created in `startRecording` and released on stop. It is held only for 10 s while the
tracker connects (start and watchdog re-arm). PPG delivery needs no hold: on `PPG_CONTINUOUS` the
sensor hub wakes the CPU for each batch and the estimator runs inside that callback; on
`PPG_ON_DEMAND` the sensor hub driver holds its own kernel wake lock (`ssp_wake_lock`) while the
PPG streams and the CPU never suspends.
0.10.4 to 0.10.8 held the lock for the whole night, and 0.10.9 and 0.10.10 held it again for 1 s from
every PPG sample (~100 `acquire` calls per second); both drained the battery (issue #13). Measured on
a Galaxy Watch5 Pro, screen off, while recording: about 124 mAh/h with the per-sample hold, 38 mAh/h
without it, with the same coverage (1500 of 1508 s); about 12 mAh/h when not recording. The nights
that failed before 0.10.4 failed because recording never started (no SET_OPERATION_MODE), not for
lack of a wake lock. The SHM twin already holds
`WAKE_LOCK`. A failure to get the lock is logged, never thrown.

### Auto-resume after a process restart

On start the adapter writes the marker file `<filesDir>/shminterop-spo2/recording`; it is deleted
when the recording stops. In a new process, on the first entry (`register` or `setAttribute`), if
the marker exists and the newest stored second is less than 30 minutes old (`AUTO_RESUME_MS`), the
adapter records again without a listener and logs `start: auto-resuming after a process restart`.
A stale marker is deleted, and so is the marker of a stored night whose oldest second is more than
12 hours old (`MAX_NIGHT_MS`); with no marker nothing is resumed. The next listener that calls
`register` adopts the recorder role (its `unregister` then stops the recording). A listener that
sends GET_VERSION gives the adopted role up again, so the version detector SHM runs at app open
(register, GET_VERSION, unregister) does not stop a resumed night. SET_OPERATION_MODE ties the
recording to its sender as usual, and GET_DATA is answered normally and stops the recording (see
"End of the night" above), also when no listener owns it.

### Fallback start

SHM's sleep start (`cc.start()`) registers a listener and then sends SET_OPERATION_MODE, but skips
the latter when its stored apnea version is not V1/V2 ("Skipping operation mode: final apnea
version not ready"). So 5 s (`FALLBACK_START_MS`) after each `register` a one-shot check runs: if
that listener is still registered, nothing is recording and the listener has sent neither
SET_OPERATION_MODE, GET_VERSION nor GET_DATA since registering, the adapter starts recording tied
to it and logs `start: no SET_OPERATION_MODE <n> s after register; recording anyway`. The version
detector (GET_VERSION within about 2 s, then unregister) never triggers it.

### Sharing the PPG tracker with blood pressure

`BpAdapter` uses `PPG_ON_DEMAND` from the same appId, with only `GREEN` selected. When the
recording uses the same tracker type (before 0.11.3, and still on the `PPG_ON_DEMAND` fallback),
the two cannot run side by side, because the Health Tracking service keeps one tracker per appId
and tracker type ([protocol](health-tracking-protocol.md), codes 1 and 3):

- BP's `createTracker` replaces the recording's tracker while the sensor is already streaming with
  RED/IR, so BP gets batches whose green channel is all zeros (`BpAdapter: stats: ... min=0 max=0
  ... adc abnormal=100/100`);
- the recording's watchdog then sees no batches, re-arms, and its `unsetEventListener` detaches
  BP's listener. BP gets nothing at all after that, SHM's drain logs `isReadBufferInvalid` every
  10 ms and the calibration screen freezes (seen at ~40 % on a Galaxy Watch7, One UI 8 Watch,
  issue #44).

With `PPG_CONTINUOUS` the trackers differ, but both still drive the same optical sensor. So
`BpAdapter.start` calls `SpO2Adapter.yieldPpg("blood pressure")` before arming its tracker and
`BpAdapter.stop` calls `reclaimPpg`. While yielded, the recording stops its tracker, the watchdog
does not re-arm it, and a recording that starts meanwhile arms it only when it is released. The
night keeps its stored seconds; the BP span has no samples, like any other gap. If BP never
releases it, the watchdog takes it back after `YIELD_MAX_MS` (5 min) and also stops the BP
tracker (BP hands `SpO2Adapter.yieldPpg` a release hook for this). Otherwise the BP tracker would
keep the shared service key and the reclaimed tracker would wait for it (see below). The journal records
`PPG tracker yielded to …` and `PPG tracker reclaimed from … (released by … | not released after
5 min (safety bound))`.

The service keeps one listener per appId and tracker type, so the old tracker and the next one of
the same type share a key. Every `PpgTracker` holds that key in a process-wide gate
(`TrackerKeyGate`) from before its code 1 until after its own code 3, and the next tracker waits
for it before its code 1 (the journal says `… is still held by a stopped tracker; waiting for its
cleanup`). `PpgTracker.stop` waits up to 2 s for an arm already in flight. An arm still blocked in
a service call after that does the cleanup itself when the call returns: code 3 for a registration
the service accepted, then it gives the key back and unbinds. So a late code 2 of the old tracker
can never replace the next tracker's listener, and its code 3 can never detach it.

### GET_DATA coverage log

The answer is the dense 1 Hz grid of the window with 0 for every second without a valid value;
holes are never filled, because SHM itself treats 0 as an invalid second and its 70 % threshold
is what guards the result against an unreliable night. The log line reports the share of non-zero
seconds, e.g. `GET_DATA a..b -> 3 event(s), coverage 64.2% (SHM needs 70%)`, so a rejected night
can be told apart from a recording that did not run.

### Diagnostics (night journal)

Logcat rotates within minutes, so by the time a morning log is exported the overnight lines are
gone. The adapter therefore keeps a small journal, `shminterop-spo2/events.log` in the app's
external files dir (`Android/data/<package>/files`, or the internal files dir without shared
storage) (`NightLog`): one line per event, `<epoch ms> <text>`, append-only, newest 300 lines kept (the file
is rewritten once it passes 400 lines). Entries recorded before an application context exists are
buffered and written on attach; every I/O error is swallowed.

Recorded: first entry in the process, register / unregister (listener identity, recorder or not),
each command (SET_OPERATION_MODE with its mode, GET_DATA window, GET_VERSION, FLUSH), recording
start (new night, resumed with N s, auto-resume after a restart, fallback start) and stop, tracker
armed / unsupported / connection failed / ended / error, watchdog re-arms, the stops at GET_DATA
and at the safety bounds (night longer than 12 h, no listener owned the recording for 10 min; all as
`recording stop: ...`), skipped auto-resume of a too-old night, wake lock not acquired,
persistence and delivery failures, the orientation decision, and every 15 minutes while recording
one aggregate (valid/total seconds of the period, stored total, and the battery level when it can
be read, e.g. `period: valid 900/900 s, stored 1792 s, battery 54%`; read through `BatteryManager`,
which wakes nothing and registers no receiver). The per-minute stats stay in logcat only.

Two entries explain a night that stops short. After `process start` the journal records how the
previous process of the app ended (`ActivityManager.getHistoricalProcessExitReasons`): `previous
exit: <reason> (<description>) at <time>, importance <n>, pss <kB>, rss <kB>` (reasons such as
`LOW_MEMORY`, `CRASH`, `SIGNALED`, `FREEZER`; an unknown code prints its number), or `previous exit:
none recorded`. A watch that shut down (for example on an empty battery) may leave no exit record,
so compare the time of the record with the last journal entry before the gap. The first `SDK_POLICY_ERROR` of a streak is journaled once, as `tracker onError
SDK_POLICY_ERROR: the Health Tracking service refused this app (Health Platform developer mode
off?); retrying with backoff`, and not again for the rest of the streak (logcat still gets each one);
the watchdog line then adds `(policy errors: K, next check in M s)`.

On GET_DATA, after the answer was handed to delivery, the adapter logs (tag `SpO2Adapter`) one
`night: window <start>..<end> (<n> s), coverage X%, recording=..., recorder=..., stored N s (V valid)
<first>..<last>, wake lock held=...` line, then `night-event: HH:mm:ss <text>` for every journal
entry since two hours before the window start (watch local time). A log export taken right after
the morning GET_DATA is thus enough to tell whether recording never started, the tracker failed
or the store was lost.

The external files dir is readable by the adb shell user, so the patcher's watch log capture also
reads the journal file itself (`files/*spo2/events.log`: builds rewrite the `shminterop`
placeholder in the folder name), when it connects and every 10 minutes after, and adds each new entry
as `spo2-journal <package> <yyyy-MM-dd HH:mm:ss.SSS> <text>` (phone local time). Any log export
therefore holds the last nights, without waking or changing the watch app. When the first read
finds no journal in any monitored app, the capture adds one `spo2-journal: no night journal found;
<package>: <cat error> (exit N); ...` line, which tells a watch build older than 0.10.7 (no such
file) from a storage the shell cannot read (permission denied). The phone capture reads no journal.

## 5. Simulation mode (end-to-end test without sleeping)

Set the system property `debug.shminterop.spo2_sim` to `<hours>[:<eventsPerHour>]`, for example
`adb shell setprop debug.shminterop.spo2_sim 5:20`. The property is read (through `getprop`) at
every GET_DATA; while it is set, the answer ignores the recorded data and the requested start and
is a deterministic synthetic night (`SyntheticNight`, fixed seed) of hours x 3600 seconds ending at
`endTimestamp`: baseline 96-97 % with small noise and `eventsPerHour` (default 10) desaturation
events per hour, each a drop of 4-8 points over 15-25 s and a recovery over 10-15 s, clamped to
70..100. Every use is logged as `SIMULATION`. Recording keeps running normally. Clear it with
`adb shell setprop debug.shminterop.spo2_sim ""`.

## 6. Test-only sleep/wake driver

Samsung's Health Services build has no synthetic sleep, and the apnea service of SHM is guarded by
a signature permission, so adb cannot start it; the SHM process itself can (same uid).
`ApneaTestDriver` is started on the first adapter entry call, or on the first sensor-availability
check (`WatchOverrides.sensorAvailability`, which SHM runs at start-up). If the system property
`debug.shminterop.apnea_drive` is empty at that moment nothing happens at all (no thread). Otherwise
a daemon thread polls it every 3 s and on each CHANGE of the value (the first value read counts):

- `sleep` sends sleep state SLEEPING (0), `wake` sends AWAKE (1), anything else is ignored (logged).
- Sending is what the app's own forwarder does (smali `c72`): an `Intent` for the class
  `com.samsung.android.shealthmonitor.apnea.control.ApneaMonitoringService` (loaded by name through
  the application class loader), action `com.samsung.android.shealthmonitor.apnea.whs.activity`,
  int extra `sleep_state`, long extra `sleep_time`, started through `WatchOverrides.startService`
  like the app's own starts (pattern `watch-apnea-quiet-service`: a plain start, a foreground start
  only when the system refuses it).
- `sleep_time` is now, except for SLEEPING while the simulation of section 5 is on: then it is now
  minus the simulated night's length, so the sleep window matches the synthetic data. The apnea
  library ignores sleep shorter than 1 h.

Set the property before the SHM process starts, e.g.
`adb shell setprop debug.shminterop.apnea_drive sleep`, later `... wake`. The same value twice does
nothing; set another value in between to repeat a transition. Test-only: inert unless the
property is set.

Things that get in the way of a run:

- Without the Doze allowlist grant the plain start is refused and Android also refuses the
  foreground start from a background app (`ForegroundServiceStartNotAllowedException` in the
  driver's log), so then keep SHM open on the watch when the property changes.
- Health Services re-delivers its last real sleep state when SHM's listener reconnects; a stale
  AWAKE can arrive right after the driver's SLEEPING.
- After a night is evaluated the library closes the day: it asks for a 7.5 h timer
  (`millisecTimeToRequest = 27000000, ignoreNextSleepDetection = true`) and logs
  `Apnea1Manager not yet` for every sleep onset until it expires. A second run the same day needs
  that wait.

## 7. Tests

`watch-mod/test/run-tests.sh` covers the estimator (known R, every gate,
bucketing, gap), the synthetic night, the answer chunking and the store, the
adapter flow with doubles (including the 6 h resume, auto-resume, fallback start, orientation
check, wake lock, coverage and the PPG hand-over to BP), the driver
logic and the red/IR parsing. The host tool `shminterop.spo2.Spo2CsvCheck <probe.csv>` runs the
estimator with the adapter's orientation over a probe CSV, to compare with
`analyze.py --swap`.
