# Workout recorder (watch bridge)

`WorkoutService` in the watch bridge records one workout at a time through Health Services
(`androidx.health:health-services-client`, bundled into the bridge) and writes it to a JSON file on the
watch. This is the first slice: there is no UI, no phone link and no Health+ writing yet. The sensor
route for passive all-day data is a different component, see [shealth-local-sync.md](shealth-local-sync.md).

## Start and stop

`WorkoutService` is a foreground service (`foregroundServiceType="health|location"`) and is not
exported. Intents (explicit, to the service):

| Action | Extra | Effect |
|---|---|---|
| `shminterop.shmbridge.watch.action.WORKOUT_START` | `sport` = `running`, `walking` or `cycling` | starts a workout, or resumes one of ours that is still running |
| `shminterop.shmbridge.watch.action.WORKOUT_STOP` | none | ends the exercise, writes the final file, stops the service |

From adb, use the receiver. It is exported but guarded by `android.permission.DUMP` (shell and the app
itself only), like `BridgeActionReceiver`, and only forwards to the service:

```bash
adb shell pm grant shminterop.shmbridge.watch android.permission.ACCESS_FINE_LOCATION   # for the GPS track
adb shell am broadcast -n shminterop.shmbridge.watch/.WorkoutActionReceiver \
    -a shminterop.shmbridge.watch.action.WORKOUT_START --es sport running
adb shell am broadcast -n shminterop.shmbridge.watch/.WorkoutActionReceiver \
    -a shminterop.shmbridge.watch.action.WORKOUT_STOP
adb logcat -s SHMBridgeComms | grep workout:      # states and sample counts, never values
adb shell run-as <pkg> ls files/workouts           # debug builds only
```

Runtime permissions are not requested by this slice. The service checks the grants and records what is
missing in the file's `flags`: `ACTIVITY_RECOGNITION` is required (without it nothing starts),
`BODY_SENSORS` or `health.READ_HEART_RATE` gives heart rate, `ACCESS_FINE_LOCATION` gives the GPS track
and the `location` foreground service type.

## What is recorded

`getCapabilitiesAsync()` decides what is asked for: only data types the watch supports for the sport,
and for which the permission is granted, go into the `ExerciseConfig`. Candidates: `HEART_RATE_BPM`,
`LOCATION` (GPS on), `DISTANCE_TOTAL`, `CALORIES_TOTAL`, `SPEED`, `ELEVATION_GAIN_TOTAL`,
`ELEVATION_LOSS_TOTAL`, `ABSOLUTE_ELEVATION` and, for walking and running, `STEPS_TOTAL`. Auto-pause is
off; pauses are the ones Health Services reports.

An exercise already running for this app (the process was killed) is resumed, not started a second
time. If another app owns an active exercise, the start is refused and logged.

Health Services stamps data with the time since boot. The wall-clock time is
`bootEpoch + durationFromBoot`, where `bootEpoch = System.currentTimeMillis() - SystemClock.elapsedRealtime()`
is read once per update (the same as `DataPoint.getTimeInstant(bootInstant)`).

## Files

`files/workouts/<uuid>.json`, one per session, written atomically (temporary file, then rename). A
checkpoint of the running session is written on start, on every pause or resume and at most every 60 s;
the final file when the exercise ends. On the next service start, any file still `in_progress` whose
exercise is no longer active is closed as finished with `endReason` `recovered`, ending at its last
known activity. Times are wall-clock milliseconds since the epoch; a value that was not recorded is
`null`.

```json
{
  "schema": 1,
  "id": "<uuid>", "sport": "running", "status": "in_progress | finished",
  "start": 1700000000000, "end": null, "endReason": "user | auto | recovered | null",
  "updated": 1700000060000, "gps": true,
  "flags": ["location_permission_missing", "heart_rate_permission_missing", "gps_unsupported",
            "unsupported:<data type>", "resumed_without_checkpoint"],
  "checkpoint": [1700000060000, 58000],
  "pauses": [[1700000100000, 1700000130000]],
  "totals": {"distanceM": 0, "caloriesKcal": 0, "steps": 0, "elevGainM": 0, "elevLossM": 0,
             "altMinM": 0, "altMaxM": 0},
  "hr": [[t, bpm]], "loc": [[t, lat, lon, alt, accuracyM]], "speed": [[t, mps]],
  "summary": {"start": 0, "end": 0, "activeMs": 0, "distanceM": 0, "caloriesKcal": 0, "steps": 0,
              "hrMean": 0, "hrMax": 0, "hrMin": 0, "speedMeanMps": 0, "speedMaxMps": 0,
              "altMinM": 0, "altMaxM": 0, "elevGainM": 0, "elevLossM": 0}
}
```

- `checkpoint` is the latest `[time, active duration]` pair Health Services reported; the active
  duration is that value plus the time after it that is not inside a pause. Without a checkpoint it is
  the time since `start` minus the pauses. An open pause has `null` as its end until the session ends.
- `summary` exists only in finished files and is derived: readers may recompute it. Mean speed is
  distance over active time (the mean of the speed samples when there is no distance); maximum speed is
  the largest sample.
- Series are strictly increasing in time; a sample that is not newer than the last one of its series
  is dropped. Heart-rate samples outside 20-300 bpm and samples with no skin contact are dropped.

The pure-Java logic (`WorkoutSession`, `WorkoutCodec`, `WorkoutStore`) is tested on the host:
`shm-bridge/watch/test/run-tests.sh` (`WorkoutCoreTest`). The service itself needs a watch.
