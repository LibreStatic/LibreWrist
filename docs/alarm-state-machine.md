# Alarm state machine

How a phone alarm reaches the watch when the watch has to ring it on its own (the fallback),
written as states, events and invariants. The bridges' decisions live in four Android-free classes in
`shm-bridge/common`. The Android classes only read inputs, persist state and call the platform:

| Class | Runs on | Adapter | Decides |
| --- | --- | --- | --- |
| `AlarmNextPublisher` | phone | `CommsHub.readAlarmNext` | when to send `alarm/next`, settling and follow-up timers |
| `AlarmCore` (+ `AlarmSlot`) | watch | `AlarmMirror` | the saved occurrences, their arming, what a fire does |
| `ForkOwner` | watch | `AlarmFork` | who owns the fork's single alert, stop and action routing |
| `RingerOwner` | watch | `AlarmRinger` | whose ring the bridge's own ringer sounds, button routing |

Another one, `ShownAlert` in `shm-bridge/alarm-fork`, runs inside the fork (adapter `Link`) and
decides whether a stop ends what the fork shows when the stop is carried out.

`AlarmWindow` (phone) classifies Clock notifications as the ring or a pre-alarm reminder. It feeds
the phone's `alarm/ring`. Its history gets trigger times from two producers: a schedule read
that handles a request (a callback or a hello), and a notification that looks like a ringing Clock
alarm, which records the Clock app's live next alarm (`CommsHub.ringAllowed`) before it is classified.
A timer read alone (the settling retry with no request, or the follow-up) never adds one.

## Phone: `alarm/next`

State: the request flags (a callback or hello whose read has not settled yet, and one whose send
the link queue has not accepted yet), the last pair read (Android's
trigger time, the time to mirror) and when it was first seen, the follow-up flag, and the last
time the link queue accepted.

- **Request** (Android's next-alarm callback, or the watch's hello): sets both request
  flags and reads.
- **Read**: a new wide pair (the time to mirror is more than 65 min after Android's alarm clock, as
  with Xiaomi's Bedtime reminder) waits 1.5 s and is read again (the retry). Once settled, a wide
  pair schedules a single follow-up read 10 s later, which catches a Xiaomi setting written without
  a callback. A settled read clears the first flag, so a later timer read does not teach the
  ring history. A request always sends. A timer read with no send pending sends only a time the
  queue has not accepted yet.
- **Another app's alarm clock**: while Android's next alarm clock belongs to another app, or names no
  owner, the Clock app's next ring is Xiaomi's setting when it is current (`AlarmWindow.behindAnother`).
  It is paired with Android's time, so a wide pair settles and gets its follow-up read too; the ring
  history learns only the setting's time. Without that setting the read is "no alarm".
- **Send**: only an accepted send is recorded, and only it clears the second flag. A refused one is
  sent again by the next read or hello, even for a time accepted earlier: the watch may have
  dropped its copy since (alarm sync turned off and on). A frame dropped by a disconnect is sent again by the hello after the reconnect, since
  every hello is a request.

## Watch: occurrences

Persisted state (`AlarmCore.State`, one synchronous commit per event, before the platform is
asked): `t`, the phone's occurrence; `snooze`, the snooze of a ring that happened only on the
watch, and `snoozedRing`, the name of that ring; `slots` and `legacy`, for the upgrade from watch
bridge 1.18; `ringAt`, the last `alarm/ring`. `slots` is saved as a mark in the key where 1.18 keeps
its armed fire: every change by 1.18 replaces or removes it, so the mark means that 1.19 or later
wrote last. Each occurrence has its own platform alarm (request codes 1 and 3), armed at
occurrence + 5 s. The fire intent carries that fire time.

| Event | Effect |
| --- | --- |
| `alarm/next` (t) | `t` replaced; an unchanged time keeps its occurrence, due or not; a new time already past is not kept; `snooze` untouched |
| user snoozes a watch-only ring | `snooze` = now + 10 min - 5 s. It replaces a pending watch snooze, unless that one was taken on a newer ring (a late Snooze from the fork or `AlarmRinger`) |
| fire (fire time f) | dropped unless f - 5 s is a saved occurrence and now >= f - 1 s; otherwise consumed (both slots if equal) and committed, then rings unless a ring is sounding or a phone ring arrived from 1 min before it. A fire armed by watch bridge 1.18 carries no fire time: it is always handled, as in 1.18, and consumes the saved `t` |
| `alarm/ring` | `ringAt` = now |
| boot, package replaced, exact-alarm permission change | occurrences whose fire is 10 min overdue are dropped |
| any event, first after 1.18 | a separate `snooze` from before a downgrade is dropped; a saved `t` within 10 min of now is copied to `snooze` and marked; the first `alarm/next` drops the copy if it names the same time |

`alarm/next` (every hello brings one), a handled fire, the user's watch snooze and a re-arm (boot,
package replaced, exact-alarm permission change) each arm both slots again on the platform, or
cancel an empty one. Turning alarm sync off cancels both. `alarm/ring` and a dropped fire change
no arming.

## Fork: alert owner

`ForkOwner` holds one current owner: nobody, the watch's own ring, or one phone alarm by id, plus
whether the alert is sounding, and a history of the alerts replaced in the last minute. A phone ring takes the alert, and so does a local ring when the fork
is free. A phone `alarm/stop` reaches the fork only while the alert is that phone alarm's. Each
ring names its alert, and the fork echoes that name in the user's Snooze or Dismiss, which may
reach the bridge after the next ring took the alert. A replay of a live phone ring (the phone
resends active rings when it syncs) keeps the alert's name, also when another live ring took the
fork in between. The Clock app may reuse an id, so the phone names each ring (`ring` in `alarm/ring`,
the post time it was first seen with) and the watch sends that name back with the action. The phone
checks it on arrival and before every retry step: an action never reaches a later ring. Only the
notification events tell an update of a ring from the next one (`RingBook`): a sync leaves a known
ring's record alone, and if the active notification is newer than that record, the action first waits
for its events (up to 0.5 s). If none explains the change, the action is not applied and the watch
rings again under a new name. The names are saved, so a ring keeps its name when the phone's process
dies, unless its notification changed meanwhile. Each of the watch's own rings is another
occurrence and gets a new name. Once a newer one of them was snoozed, an action on the older one is
ignored while that snooze is pending: the watch keeps one snooze, the newer choice, whether the rings were in the fork or in `AlarmRinger`. The action goes to the owner of the
alert it names, the current one or an earlier one in the history. It is not sent for an alert already
handled, or for a phone ring that the phone has already ended (its `alarm/stop` arrived). The owner changes only once the start was handed to the
fork, so a failed start leaves the alert that is still showing as it was. A start can still fail
inside the fork (Samsung's alarm service does not start). Every start has its own identity, also a replay
that keeps the alert's name. The fork reports the start that failed (`/w_alarm/failed`), unless its
alert is showing already, and the bridge gives the alert back to the last owner whose own start did not fail, however many
starts failed meanwhile. If the phone
stopped that owner's ring in between, the bridge sends the stop then. `AlarmRinger` rings the ring
that failed, unless the phone stopped it, the user already acted on it or a later ring took the fork. A report on a start that a
newer start of the same alert followed is ignored. If the reports arrive out of order, the ring of the
latest start keeps `AlarmRinger`.

A stop names the alert it ends and that alert's last start, and the fork compares them with what it
shows when it carries the stop out (up to 2 s after its last start), not when it arrives. A stop that is late or delayed never ends
a newer alert. One that overtakes starts of its alert keeps them all from ringing, and ends the alert if
it shows already. A start that arrives after a newer one is dropped too (Android may launch the newer
of two pending ones first). If another alert shows, the fork reports the dropped start like a failed one, so the
bridge gives the alert back to its owner. When the bridge knows of no alert (after a process death), the stop names
nothing and ends whatever shows; a start that failed does not change that.

## Bridge's own ringer: owner

`AlarmRinger` rings when the fork is missing, busy or cannot start. A phone ring takes over a ringer
that already sounds. `RingerOwner` numbers each owner, and the buttons carry the number of the owner
they show, so a press handled after the ringer changed owner still goes to the one the user saw. The
ring that took over keeps sounding.

## Invariants

1. **Ownership.** Only `alarm/next` changes `t`. Only the user's snooze on the watch (and its
   fire) changes `snooze`. A phone update never drops a watch snooze.
2. **Occurrence identity.** A fire names its occurrence by its fire time. It rings only while that
   occurrence is saved, so a fire dispatched before a replacement, a second delivery, or an intent
   whose extras were updated for a newer arming never rings early, rings twice or clears its
   successor. The one exception is a fire armed by watch bridge 1.18, which carries no fire time.
   It is handled as the saved `t`'s, as 1.18 did. This happens at most once per slot after the
   upgrade.
3. **At most once.** An occurrence is consumed and committed before it rings.
4. **Scheduling.** Every event that arms (above) asks the platform again for every saved
   occurrence. Nothing saved is taken as proof that an earlier arming was accepted. A slot never waits for the other
   one to fire before it is armed.
5. **Cancellation.** A phone occurrence replaced or cleared before its fire is handled does not
   ring. Being overdue is not cancellation: an occurrence leaves only when its fire is consumed,
   `alarm/next` replaces it, or a re-arm finds it 10 min overdue.
6. **Coverage.** A local fire is suppressed only by a phone ring (`alarm/ring`, or the fork ringing
   a phone ring) from 1 min before the occurrence on, or while `AlarmRinger` sounds. The watch's
   own ring in the fork covers nothing, and a newer one replaces it: the fork does not report its
   timeout, so an alert that ended on its own would silence a later alarm.
7. **Migration.** The 1.18 state is migrated before any event changes it. A migrated copy is
   uncertain until the first `alarm/next` settles it.
8. **Delayed delivery.** What is saved when the receiver runs decides, not what was saved when the
   platform dispatched the fire.
9. **Process death and reboot.** Saved state survives a process death, and platform alarms
   survive it too. A reboot clears the platform alarms; the boot re-arm restores them and drops
   occurrences 10 min overdue.
10. **Reconnection.** After a reconnect and 30 s without changes, the watch holds the phone's live
    next ring.
11. **Fork.** A phone stop never ends the watch's own ring or another phone alarm's alert. A local
    ring never takes over a phone alert, and not within 2.5 s of a stop (which an older fork, whose
    stops name nothing, applies up to 2 s after its last start). An action reaches the owner of the alert it was taken on, and is
    never sent for a phone ring the phone has ended, nor applied to a later ring that reuses its id. The alert of a phone ring that ended goes away,
    also when a later start failed inside the fork. A ring the fork reports it could not start rings
    in `AlarmRinger`.

## Tests

`shm-bridge/common/test/.../AlarmSimTest.java` runs these five classes together against a simulated
phone (Clock app, Android's next alarm clock, other apps' alarm clocks, Xiaomi's setting), link (refused sends, frames dropped
by a disconnect, reconnect hellos that replay the live ring, reused ids), platform (refused arming, delivery jitter, receiver delays,
duplicate deliveries, updated extras), process deaths at the commit points, reboots, the fork's
single alert with its delayed and late stops, late user actions and failed starts, and `AlarmRinger`. An independent reference model reads only
what the watch received, which fires the platform delivered and when, what the user did and what
rang, and decides from the invariants above what had to ring. Scripted sequences cover each
historical finding. `AlarmSlotTest` and `AlarmWindowTest` cover the helpers, and the phone's
`RingBookTest` the ring names and `ClockRingTest` which notifications ring. Run with
`-Dsim.runs=N` for more random runs (300 per mode by default).

## Accepted limitations

- The fallback covers a link that is down. If the link is up but the phone does not send the ring
  (for example, a ring misread as a reminder), the Clock app's next-alarm change cancels the
  fallback before it fires. This is pre-existing.
- After a bridge process death, the bridge no longer knows who owns the fork's alert: a phone stop
  may end it and a local ring may take it over. This is pre-existing and not made worse here.
- An Alarm fork built before 0.15.36 names no alert, compares no stop and reports no failed start,
  so its actions go to the current owner, and a stop that reaches it more than 2.5 s late can end a
  newer alert. The
  next build rebuilds the fork, since its injected code changed.
- The fork names the new alert once it has handed the start to Samsung's alarm service, which
  shows it a moment later. An action taken on the old alert in that moment names the new one.
  A failure of that service after Android accepted its start is not reported, and a report is lost
  if the bridge process dies before it arrives: that ring is then silent, as before 0.15.36.
- An action from a watch bridge older than 1.19 names no ring: the phone takes it for the one
  ringing when it arrives.
- Right after an upgrade from watch bridge 1.18, a saved phone alarm due within 10 min may be a
  snooze. If the first `alarm/next` cancels or moves it, it is kept as a snooze and rings once at its
  old time. The 1.18 state cannot tell both apart, and losing a real snooze would be worse.
- A watch bridge downgraded to 1.18 does not know the separate snooze: it keeps the phone's alarm and
  loses a pending watch snooze, also after the next upgrade if 1.18 changed anything meanwhile
  (including alarm sync switched off). A snooze saved by 1.18 is kept as in the first upgrade.
- An alarm action that waits for the phone's notification events is dropped if the ring ends in that
  time (0.5 s at most), as is one that arrives just after the ring ended. The watch gets the
  `alarm/stop` of that ring, not a separate answer. If the link goes down in that time, the watch
  rings again after the reconnect: every hello replays the live rings under their current names.
- A state write that fails twice still arms the alarm. If the process also dies before the fire, the
  fire finds the older state and is dropped.
- One watch snooze at a time: snoozing a second watch-only ring replaces a pending one.
- A process death between the commit and the platform call can leave an occurrence unarmed until
  the next event (a hello re-arms it); one between consuming a fire and ringing loses that ring.
- A Xiaomi setting written without a callback and missed by the follow-up read stays stale until
  the next callback or hello.
- A refused send with the link still up waits for the next read or hello.
