package shminterop.shmbridge.watch;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import shminterop.shmbridge.common.AlarmSlot;

/**
 * Mirror of the phone's next alarm ({@code /__bridge__/alarm/*}).
 *
 * <p>A single platform alarm managed with {@link AlarmManager#setAlarmClock}. It rings even if
 * the link is down. Two occurrences share it ({@link AlarmSlot}): the phone's next alarm, replaced
 * on every {@code alarm/next} ({@code t=null} clears it), and the snooze of a ring that happened
 * only on the watch, which a phone update does not touch. The earlier one is armed; once it fires,
 * the other one is armed. Both instants are kept in SharedPreferences and re-armed on
 * BOOT_COMPLETED / MY_PACKAGE_REPLACED. A fire carries the fire time it was armed for, which names
 * its occurrence; a fire whose occurrence is no longer saved is dropped, so a fire dispatched
 * before a replacement neither rings early nor clears the replacement.</p>
 *
 * <p>Anti-duplicate (contract): the local alarm fires at {@code t + 5 s}; if by
 * then {@code alarm/ring} arrived from the phone (or it is already ringing), the local one is suppressed.
 * If the {@code ring} arrives late with the local one ringing, the local ring adopts the
 * phone's id (Snooze/Dismiss then go to the phone).</p>
 *
 * <p>With {@link AlarmFork#enabled} the alarm is handed to the fork of Samsung's Alarm app
 * (native UI, fed by the bridge). If the fork is not available,
 * {@link AlarmRinger} rings as a fallback.</p>
 *
 * <p>Alarm sync can be switched off by the installer (extra {@code alarms=false} of the START
 * broadcast, see {@link #syncEnabled}). Off means no ring by any path: {@code alarm/next} and
 * {@code alarm/ring} are ignored, the local alarm is cancelled and nothing is written to
 * Samsung's Alarm app. {@code alarm/stop} is still handled so that a ring in progress can end.</p>
 */
public final class AlarmMirror {

    static final String PREFS = "bridge_alarm";
    static final String K_T = "t";            // the phone's next alarm instant (epoch ms)
    static final String K_SNOOZE = "snooze";  // snooze of a watch-only ring (epoch ms)
    static final String K_FIRE = "fire";      // armed fire, written by 1.18 and earlier; only removed now
    static final String K_SLOTS = "slots";    // set once the snooze has its own slot (1.19 on)
    static final String K_RING_AT = "ringAt"; // last alarm/ring received (epoch ms)
    static final String K_SYNC = "sync";      // alarm sync on (absent = on)
    /** Extra of the fire intent: the fire time it was armed for. */
    static final String EXTRA_FIRE = "fire";
    static final long GRACE_MS = AlarmSlot.GRACE_MS;
    static final long SNOOZE_MS = 10 * 60 * 1000L;
    /** A phone ring that arrived up to this much before t counts as "this alarm's". */
    static final long RING_MATCH_BEFORE_MS = 60000;

    private AlarmMirror() {}

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Alarm sync is on (default): the installer did not switch it off. */
    static boolean syncEnabled(Context c) {
        return prefs(c).getBoolean(K_SYNC, true);
    }

    /** Stores the installer's switch (START extra {@code alarms}); turning it off drops any armed local alarm. */
    static synchronized void setSyncEnabled(Context c, boolean on) {
        boolean was = syncEnabled(c);
        prefs(c).edit().putBoolean(K_SYNC, on).apply();
        if (on != was) {
            Log.i(BridgeHub.TAG, "alarm sync " + (on ? "on" : "off"));
            BridgeHub.get(c).ownCapsChanged();
        }
        if (!on) {
            cancel(c);
            SamsungAlarm.cancelSync(c);
            prefs(c).edit().remove(K_T).remove(K_SNOOZE).remove(K_FIRE).apply();
        }
    }

    /**
     * {@code alarm/next}: replaces the phone's alarm; {@code t == null} clears it. A watch-only
     * snooze is kept. An unchanged time keeps its occurrence, so its fire stays valid even when due,
     * and Android is asked again in case it refused the earlier arming. A different time, or a time
     * already past on the watch, replaces it and its fire is dropped.
     */
    static synchronized void setNext(Context c, Long t) {
        if (!syncEnabled(c)) {
            Log.i(BridgeHub.TAG, "alarm/next ignored: alarm sync is off");
            return;
        }
        SharedPreferences p = prefs(c);
        long now = System.currentTimeMillis();
        long next = t == null || t <= 0 ? 0 : t;
        if (next == p.getLong(K_T, 0)) {
            Log.i(BridgeHub.TAG, "alarm/next: t=" + (next == 0 ? "null" : String.valueOf(next)) + " unchanged");
        } else if (next == 0) {
            p.edit().remove(K_T).apply();
            Log.i(BridgeHub.TAG, "alarm/next: no alarm");
        } else if (!AlarmSlot.live(next, now)) {
            p.edit().remove(K_T).apply();
            Log.i(BridgeHub.TAG, "alarm/next: t=" + next + " in the past: not scheduled");
        } else {
            Log.i(BridgeHub.TAG, "alarm/next: t=" + next + " (in " + ((next - now) / 1000) + " s)");
            p.edit().putLong(K_T, next).putBoolean(K_SLOTS, true).apply();
        }
        arm(c);
    }

    /**
     * Arms the managed alarm for the earlier occurrence (the phone's alarm or a watch-only snooze),
     * GRACE after its instant, and asks Android every time: nothing saved proves that an earlier
     * arming was accepted. An overdue occurrence is armed too: its fire was not consumed, so the
     * platform delivers it at once. A second delivery of a fire finds its occurrence consumed and is
     * dropped. With no occurrence it cancels the managed alarm.
     */
    static synchronized void arm(Context c) {
        if (!syncEnabled(c)) return;
        SharedPreferences p = prefs(c);
        long t = p.getLong(K_T, 0), snooze = p.getLong(K_SNOOZE, 0);
        long at = AlarmSlot.next(t, snooze);
        if (at == 0) {
            cancel(c);
            return;
        }
        long fire = AlarmSlot.fireAt(at);
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (!am.canScheduleExactAlarms()) {
            Log.w(BridgeHub.TAG, "no exact-alarm permission (USE_EXACT_ALARM / appop SCHEDULE_EXACT_ALARM)");
        }
        try {
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(fire, showIntent(c)), fireIntent(c, fire));
            Log.i(BridgeHub.TAG, "local alarm scheduled: fire=" + fire + (at == snooze ? " (watch snooze)" : ""));
        } catch (SecurityException ex) {
            Log.w(BridgeHub.TAG, "setAlarmClock rejected: " + ex);
        }
    }

    static void cancel(Context c) {
        PendingIntent pi = PendingIntent.getBroadcast(c, 1, fireBase(c),
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (pi == null) return;
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        am.cancel(pi);
    }

    /** BOOT_COMPLETED / MY_PACKAGE_REPLACED / exact-alarm permission change. */
    static synchronized void rearm(Context c) {
        if (!syncEnabled(c)) return;
        SharedPreferences p = prefs(c);
        long now = System.currentTimeMillis();
        long t = p.getLong(K_T, 0), snooze = p.getLong(K_SNOOZE, 0);
        SharedPreferences.Editor e = p.edit().remove(K_FIRE);
        if (!p.getBoolean(K_SLOTS, false)) {
            // Saved by 1.18 or earlier, which kept a watch-only snooze in the phone's slot. A time
            // within one snooze of now may be such a snooze: keep it as one too, so a phone update
            // cannot replace it. If it was the phone's alarm, both fire together and are consumed once.
            if (snooze <= 0 && AlarmSlot.maybeLegacySnooze(t, now, SNOOZE_MS)) {
                e.putLong(K_SNOOZE, t);
                snooze = t;
                Log.i(BridgeHub.TAG, "re-arm: t=" + t + " from an earlier version kept as a possible snooze");
            }
            e.putBoolean(K_SLOTS, true);
        }
        if (AlarmSlot.stale(t, now)) {
            e.remove(K_T);
            t = 0;
        }
        if (AlarmSlot.stale(snooze, now)) {
            e.remove(K_SNOOZE);
            snooze = 0;
        }
        e.apply();
        if (t <= 0 && snooze <= 0) {
            Log.i(BridgeHub.TAG, "re-arm: no saved alarm");
        } else {
            Log.i(BridgeHub.TAG, "re-arm of the saved alarm t=" + t + " snooze=" + snooze);
        }
        arm(c);
    }

    /**
     * Fire of the local alarm (occurrence + GRACE). {@code fired} is the fire time the intent was
     * armed for (0 when armed by an earlier version); a fire whose occurrence is no longer saved is
     * dropped. The occurrence is consumed before anything rings.
     */
    static synchronized void onFire(Context c, long fired) {
        if (!syncEnabled(c)) return;
        SharedPreferences p = prefs(c);
        long saved = p.getLong(K_T, 0), snooze = p.getLong(K_SNOOZE, 0);
        if (!AlarmSlot.current(fired, saved, snooze, System.currentTimeMillis())) {
            Log.i(BridgeHub.TAG, "local alarm: fire=" + fired + " dropped, its occurrence is no longer saved");
            return;
        }
        // Armed by 1.18 or earlier (no fire time): that version armed the phone's slot.
        long t = fired > 0 ? fired - GRACE_MS : saved;
        long ringAt = p.getLong(K_RING_AT, 0);
        SharedPreferences.Editor e = p.edit().remove(K_FIRE);
        if (t > 0 && saved == t) e.remove(K_T);
        if (t > 0 && snooze == t) e.remove(K_SNOOZE);
        e.apply();
        arm(c); // the other occurrence, if there is one
        if (AlarmRinger.isRinging()) {
            Log.i(BridgeHub.TAG, "local alarm suppressed: already ringing");
            return;
        }
        // Only phone rings count as coverage: the watch's own rings belong to other occurrences.
        if (t > 0 && AlarmFork.coveredByFork(t)) {
            Log.i(BridgeHub.TAG, "local alarm suppressed: the fork rang");
            return;
        }
        if (t > 0 && ringAt >= t - RING_MATCH_BEFORE_MS) {
            Log.i(BridgeHub.TAG, "local alarm suppressed: the phone already notified (ring)");
            return;
        }
        Log.i(BridgeHub.TAG, "local alarm: no ring from the phone in " + GRACE_MS + " ms, the local one rings");
        if (AlarmFork.enabled(c)) {
            AlarmFork.ring(c, null, null, true, t > 0 ? t : System.currentTimeMillis());
        } else {
            AlarmRinger.start(c, false, null, null, true);
        }
    }

    /**
     * {@code alarm/ring} from the phone. {@code postTime} is the ring's own time (the Clock
     * notification's post time, 0 if the phone did not send it). It is used for the fork's alert
     * rather than the saved slot, which a newer {@code alarm/next} may already have moved to the
     * next occurrence.
     */
    static void onPhoneRing(final Context c, final String id, final String label, final boolean canSnooze,
                            long postTime) {
        if (!syncEnabled(c)) {
            Log.i(BridgeHub.TAG, "alarm/ring ignored: alarm sync is off");
            return;
        }
        final long now = System.currentTimeMillis();
        final long ts = postTime > 0 ? postTime : prefs(c).getLong(K_T, now);
        prefs(c).edit().putLong(K_RING_AT, now).apply();
        Log.i(BridgeHub.TAG, "alarm/ring id=" + id + " canSnooze=" + canSnooze);
        if (AlarmFork.enabled(c)) {
            // A copy of this alarm in Samsung's own Alarm app would take the audio focus and
            // silence the fork: it is dismissed around the fork's ring.
            SamsungAlarm.onForkRing(c, now, new Runnable() {
                @Override public void run() {
                    // Same lock as AlarmFork.stop: a stop from the phone either lands before the
                    // check or finds the fork ringing and stops it.
                    synchronized (AlarmFork.class) {
                        if (AlarmFork.stoppedAt >= now) {
                            Log.i(BridgeHub.TAG, "alarm/ring id=" + id + ": the phone stopped before the fork rang");
                            return;
                        }
                        if (!syncEnabled(c)) {
                            Log.i(BridgeHub.TAG, "alarm/ring id=" + id + ": alarm sync was turned off before the fork rang");
                            return;
                        }
                        AlarmFork.ring(c, id, label, canSnooze, ts);
                    }
                }
            });
            return;
        }
        AlarmRinger.start(c, true, id, label, canSnooze);
    }

    /** {@code alarm/stop} from the phone. */
    static void onPhoneStop(Context c, String id) {
        Log.i(BridgeHub.TAG, "alarm/stop id=" + id);
        AlarmFork.stop(c, id);
        AlarmRinger.stopFromPhone(c, id);
        // A copy of this alarm in Samsung's own Alarm app would keep ringing otherwise.
        long ringAt = prefs(c).getLong(K_RING_AT, 0);
        if (syncEnabled(c) && ringAt > 0 && System.currentTimeMillis() - ringAt < SamsungAlarm.USAGE_LOOKBACK_MS) {
            SamsungAlarm.dismissDuplicate(c, ringAt);
        }
    }

    /**
     * Snooze an alarm that rang only locally (no ring from the phone). It is kept apart from the
     * phone's alarm, so a later {@code alarm/next} does not replace it.
     */
    static synchronized void snoozeLocal(Context c) {
        if (!syncEnabled(c)) return;
        long t = System.currentTimeMillis() + SNOOZE_MS - GRACE_MS;
        Log.i(BridgeHub.TAG, "local alarm snoozed " + (SNOOZE_MS / 60000) + " min");
        prefs(c).edit().putLong(K_SNOOZE, t).putBoolean(K_SLOTS, true).apply();
        arm(c);
    }

    private static Intent fireBase(Context c) {
        return new Intent(BridgeAlarmReceiver.ACTION_FIRE).setClass(c, BridgeAlarmReceiver.class);
    }

    /** The fire intent, carrying the fire time it is armed for (extras do not change its identity). */
    private static PendingIntent fireIntent(Context c, long fire) {
        return PendingIntent.getBroadcast(c, 1, fireBase(c).putExtra(EXTRA_FIRE, fire),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent showIntent(Context c) {
        Intent i = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(c, 2, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
