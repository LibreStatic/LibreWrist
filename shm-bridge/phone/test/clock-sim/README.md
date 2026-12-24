# clock-sim

Test-only Android app (installed as `com.android.deskclock`, the package of Xiaomi's Clock, so the
bridge applies its Xiaomi handling; Java code in `test.deskclock.sim`; `CLOCK_SIM_PACKAGE` at build time
picks another name) that imitates the pre-alarm reminders of the Xiaomi
HyperOS 4 Clock app, to reproduce GitHub issues #54 and #57 on an emulator with the phone bridge
installed. It is never shipped, staged or prefixed.

The package contains `deskclock`, so `ClockRing.isClockPackage` treats it as the Clock app. It:

1. calls `AlarmManager.setAlarmClock()` for T with a show intent of its own activity (so
   `getNextAlarmClock()` reports this package as owner);
2. posts an "Upcoming alarm" reminder at T - lead1 and again at T - lead2. It is the worst case: the
   same notification id/tag as the ringing one, category alarm, ongoing, a full-screen intent, and
   Snooze and Dismiss actions, so it carries every marker `NotifCodec.isRingingAlarm` accepts;
3. at T posts the ringing notification (same id/tag, plus `FLAG_INSISTENT`, high-importance
   channel). Dismiss cancels it; Snooze cancels it and rings again 120 s later.

Everything is logged with tag `ClockSim` and the epoch ms.

## Build

```bash
shm-bridge/phone/test/clock-sim/build.sh
```

Uses the SDK from `config.env` (like `shm-bridge/scripts/build-bridge.sh`). Output:
`$WORK_DIR/clock-sim/clock-sim.apk` (default `~/.cache/shm-interop/clock-sim/`), signed with a
throwaway debug key generated next to it.

## Install, grant, run

Use an emulator or a test device without a `com.android.deskclock` app: AOSP images that ship the
AOSP Clock under that name refuse the install (different signature).

```bash
adb install -r ~/.cache/shm-interop/clock-sim/clock-sim.apk
adb shell pm grant com.android.deskclock android.permission.POST_NOTIFICATIONS
adb shell pm grant com.android.deskclock android.permission.WRITE_SECURE_SETTINGS   # next_alarm_clock_long
adb shell appops set com.android.deskclock USE_FULL_SCREEN_INTENT allow   # if needed
adb shell am start -n com.android.deskclock/test.deskclock.sim.MainActivity --el delay_s 300 --el lead1_s 240 --el lead2_s 180
```

All extras are optional. Defaults: alarm in 300 s, reminders 240 s and 180 s before it (they scale
Xiaomi's 60 min / 15 min). As on Xiaomi, each reminder is its own `setAlarmClock`, so
`getNextAlarmClock()` reports the reminder time first, and the real alarm time goes into
`Settings.Global` `next_alarm_clock_long`. The phone bridge needs notification-listener access and
must be running.

To cancel the simulated alarm and its reminders afterwards (not part of a run):

```bash
adb shell am start -n com.android.deskclock/test.deskclock.sim.MainActivity --ez cancel true
```

Built with another `CLOCK_SIM_PACKAGE`, the app is no longer treated as Xiaomi's Clock, so the bridge
ignores `next_alarm_clock_long` and the "after the fix" `alarm/next` lines below do not apply. If
the name still counts as a Clock app for the bridge (`ClockRing.isClockPackage`: it contains
`deskclock` or `.clockpackage`, or ends in `.clock`), `alarm/next` carries the reported pre-alert
times; otherwise it carries `t=null` and the reminders are not Clock alarms at all. Replace `com.android.deskclock` with that name in the
install, grant and start commands.

## What to compare

```bash
adb logcat -v epoch -s ClockSim SHMBridgeComms
```

- `ClockSim: scheduled T=... lead1=... lead2=...`, `reminder posted at=... T=...`,
  `ringing posted at=... T=...` are the ground truth.
- Before the fix (phone bridge 1.12): the first reminder logs `alarm/seen` and `alarm/ring`, long
  before T (the early ring of #54/#57); the notification at T sends nothing new, since that id is
  already ringing. `alarm/next` carries the reminder times (T - lead1, then T - lead2), so the
  watch's local fallback alarm would ring then.
- After the fix (phone bridge 1.13): `alarm/next t=T (alarm clock ... is a pre-alert)`; each
  reminder logs `alarm/seen` and `alarm/early ... pre-alarm
  reminder, not mirrored` (no ring, no ordinary notification); `alarm/ring` appears only for the notification posted at T
  (and after a snooze). Keep both leads above 2 min: closer than that counts as the ring.

## Xiaomi's own notifications (#57)

`--ez xiaomi true` posts what Xiaomi Clock 18.33.0 posts on HyperOS 4: no category, Chinese action
titles, the reminder under another id (not ongoing, no full-screen intent), and a snooze countdown that
reuses the ring's id on `channel_id_deskclock_snooze`. The snooze's alarm clock has no show intent.
`--el other_s N` adds an alarm clock without an owner to a running case. `--es dismiss` and `--es snooze`
set the action titles of another language.

```bash
sim=com.android.deskclock/test.deskclock.sim.MainActivity
adb shell am start -n "$sim" --ez xiaomi true --el delay_s 200 --el lead1_s 170 --el lead2_s 140
adb shell am start --activity-single-top -n "$sim" --el other_s 90
```

- Phone bridge 1.15: no `alarm/seen` and no `alarm/ring` at T, and `alarm/next t=null` once the other alarm
  clock is the earliest one.
- Phone bridge 1.16: `alarm/next` keeps T (`next_alarm_clock_long used`), `alarm/ring` at T and after a
  snooze, `alarm/stop` when it is snoozed. The reminders log `alarm/seen` only: they never ring (with
  notification sync on they are mirrored as ordinary notifications, as in 1.15).
- With `--es dismiss Arrêter --es snooze Reporter`: phone bridge 1.16 logs `snooze=false` in `alarm/seen`
  and `step 1 (notification action): no action` when the watch snoozes or dismisses; 1.17 logs
  `snooze=true` and `sent`.

## Silent bedtime (#57)

After the emulator setup above, run one case at a time. Each replaces the previous schedule.

```bash
sim=com.android.deskclock/test.deskclock.sim.MainActivity
adb shell am start -n "$sim" --el bedtime_s 90
adb shell settings get global next_alarm_clock_long
adb shell dumpsys alarm | grep -E 'SLEEP_ALARM_NOTIFICATION|com.android.deskclock'
```

Android should report bedtime in 90 seconds, but the setting should point to a ring
7 h 45 min after bedtime (with 1 h and 15 min pre-alerts). The bridge should mirror the morning ring, not bedtime. Check its initial alarm/next before bedtime, not just the update
afterwards. At bedtime ClockSim only logs the event: no ringing notification. The watch
should remain silent. There is no need to wait overnight.

To model bedtime without a real alarm (explicit zero on HyperOS 4), run the following instead. Check the setting again and expect 0.

```bash
adb shell am start -n "$sim" --el bedtime_s 90 --ez bedtime_only true
```

Clean up after either case with `adb shell am start -n "$sim" --ez cancel true`.
