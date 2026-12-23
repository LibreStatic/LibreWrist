package shminterop.shmbridge.watch;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import shminterop.shmbridge.common.AlarmCore;
import shminterop.shmbridge.common.AlarmSlot;

/**
 * Mirror of the phone's next alarm ({@code /__bridge__/alarm/*}).
 *
 * <p>Platform alarms managed with {@link AlarmManager#setAlarmClock}. They ring even if the link
 * is down. There are two occurrences ({@link AlarmSlot}), each with its own platform alarm: the
 * phone's next alarm, replaced on every {@code alarm/next} ({@code t=null} clears it), and the
 * snooze of a ring that happened only on the watch, which a phone update does not touch. Each one
 * is armed as soon as it is saved, so a fire of one never has to arm the other. Both instants are
 * kept in SharedPreferences and re-armed on BOOT_COMPLETED / MY_PACKAGE_REPLACED / exact-alarm
 * permission change. A fire carries the fire time it was armed for, which names its occurrence; a
 * fire whose occurrence is no longer saved is dropped, so a fire dispatched before a replacement
 * neither rings early nor clears the replacement.</p>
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
    static final String K_FIRE = "fire";      // 1.18: the armed fire; since 1.19 AlarmCore.MARK, which any change by 1.18 replaces
    static final String K_SNOOZED = "snoozedRing"; // name of the watch-only ring that was snoozed
    static final String K_LEGACY = "legacySnooze"; // the snooze is a 1.18 time that may be the phone's alarm
    static final String K_RING_AT = "ringAt"; // last alarm/ring received (epoch ms)
    static final String K_SYNC = "sync";      // alarm sync on (absent = on)
    /** Extra of the fire intent: the fire time it was armed for. */
    static final String EXTRA_FIRE = "fire";
    static final long GRACE_MS = AlarmSlot.GRACE_MS;
    static final long SNOOZE_MS = AlarmCore.SNOOZE_MS;
    /** Request codes of the two platform alarms (the phone's occurrence keeps 1.18's code). */
    private static final int RC_PHONE = 1, RC_SNOOZE = 3;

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
            AlarmCore.State s = load(c);
            AlarmCore.clear(s);
            save(c, s);
        }
    }

    // ---- state: AlarmCore decides, this class persists and asks the platform ----------------

    private static AlarmCore.State load(Context c) {
        SharedPreferences p = prefs(c);
        AlarmCore.State s = new AlarmCore.State();
        s.t = p.getLong(K_T, 0);
        s.snooze = p.getLong(K_SNOOZE, 0);
        s.snoozedRing = p.getLong(K_SNOOZED, 0);
        s.slots = p.getLong(K_FIRE, 0) == AlarmCore.MARK;
        s.legacy = p.getBoolean(K_LEGACY, false);
        s.ringAt = p.getLong(K_RING_AT, 0);
        return s;
    }

    /**
     * One synchronous commit per event, before the platform is asked: a later process death keeps it.
     * A failed write is tried once more. If that fails too, the alarm is armed all the same: it rings
     * unless this process also dies before then, and not arming it would never ring.
     */
    private static void save(Context c, AlarmCore.State s) {
        SharedPreferences.Editor e = prefs(c).edit();
        if (s.t > 0) e.putLong(K_T, s.t); else e.remove(K_T);
        if (s.snooze > 0) e.putLong(K_SNOOZE, s.snooze); else e.remove(K_SNOOZE);
        if (s.snoozedRing > 0) e.putLong(K_SNOOZED, s.snoozedRing); else e.remove(K_SNOOZED);
        if (s.slots) e.putLong(K_FIRE, AlarmCore.MARK); else e.remove(K_FIRE);
        if (s.legacy) e.putBoolean(K_LEGACY, true); else e.remove(K_LEGACY);
        if (s.ringAt > 0) e.putLong(K_RING_AT, s.ringAt); else e.remove(K_RING_AT);
        // The second commit has no changes of its own: it writes what the first one left in memory.
        if (!e.commit() && !e.commit()) Log.w(BridgeHub.TAG, "alarm: state not written");
    }

    /**
     * {@code alarm/next}: replaces the phone's alarm; {@code t == null} clears it. A watch-only
     * snooze is kept. An unchanged time keeps its occurrence, so its fire stays valid even when due,
     * and Android is asked again in case it refused the earlier arming. A different time, or a time
     * already past on the watch, replaces it and its fire is dropped. The first update after an
     * upgrade from 1.18 also settles a copied time ({@link AlarmSlot#keepLegacyCopy}).
     */
    static synchronized void setNext(Context c, Long t) {
        if (!syncEnabled(c)) {
            Log.i(BridgeHub.TAG, "alarm/next ignored: alarm sync is off");
            return;
        }
        AlarmCore.State s = load(c);
        String what = AlarmCore.phoneUpdate(s, t == null ? 0 : t, System.currentTimeMillis());
        save(c, s);
        Log.i(BridgeHub.TAG, "alarm/next: " + what);
        arm(c, s);
    }

    /**
     * Arms each saved occurrence (the phone's alarm and a watch-only snooze) on its own platform
     * alarm, GRACE after its instant, and asks Android every time: nothing saved proves that an
     * earlier arming was accepted. An overdue occurrence is armed too: its fire was not consumed, so
     * the platform delivers it at once. A second delivery of a fire finds its occurrence consumed and
     * is dropped. A slot with no occurrence has its platform alarm cancelled.
     */
    private static void arm(Context c, AlarmCore.State s) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if ((s.t > 0 || s.snooze > 0) && !am.canScheduleExactAlarms()) {
            Log.w(BridgeHub.TAG, "no exact-alarm permission (USE_EXACT_ALARM / appop SCHEDULE_EXACT_ALARM)");
        }
        armSlot(c, am, RC_PHONE, AlarmCore.armAt(s.t), "");
        armSlot(c, am, RC_SNOOZE, AlarmCore.armAt(s.snooze), " (watch snooze)");
    }

    private static void armSlot(Context c, AlarmManager am, int rc, long fire, String what) {
        if (fire <= 0) {
            cancel(c, rc);
            return;
        }
        try {
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(fire, showIntent(c)), fireIntent(c, rc, fire));
            Log.i(BridgeHub.TAG, "local alarm scheduled: fire=" + fire + what);
        } catch (SecurityException ex) {
            Log.w(BridgeHub.TAG, "setAlarmClock rejected: " + ex);
        }
    }

    static void cancel(Context c) {
        cancel(c, RC_PHONE);
        cancel(c, RC_SNOOZE);
    }

    private static void cancel(Context c, int rc) {
        PendingIntent pi = PendingIntent.getBroadcast(c, rc, fireBase(c),
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (pi == null) return;
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        am.cancel(pi);
    }

    /** BOOT_COMPLETED / MY_PACKAGE_REPLACED / exact-alarm permission change. */
    static synchronized void rearm(Context c) {
        if (!syncEnabled(c)) return;
        AlarmCore.State s = load(c);
        AlarmCore.rearm(s, System.currentTimeMillis());
        save(c, s);
        if (s.t <= 0 && s.snooze <= 0) {
            Log.i(BridgeHub.TAG, "re-arm: no saved alarm");
        } else {
            Log.i(BridgeHub.TAG, "re-arm of the saved alarm " + s);
        }
        arm(c, s);
    }

    /**
     * Fire of the local alarm (occurrence + GRACE). {@code fired} is the fire time the intent was
     * armed for (0 when armed by an earlier version); a fire whose occurrence is no longer saved is
     * dropped. The occurrence is consumed and committed before anything rings.
     */
    static synchronized void onFire(Context c, long fired) {
        if (!syncEnabled(c)) return;
        AlarmCore.State s = load(c);
        AlarmCore.FireResult r = AlarmCore.fire(s, fired, System.currentTimeMillis(),
                AlarmRinger.isRinging(), AlarmFork.phoneRingAt());
        if (r.kind == AlarmCore.Fire.DROPPED) {
            Log.i(BridgeHub.TAG, "local alarm: fire=" + fired + " dropped, its occurrence is no longer saved");
            return;
        }
        save(c, s);
        // The other occurrence already has its own platform alarm; asking Android again is harmless.
        arm(c, s);
        switch (r.kind) {
            case SUPPRESSED_RINGING:
                Log.i(BridgeHub.TAG, "local alarm suppressed: already ringing");
                return;
            case SUPPRESSED_FORK:
                Log.i(BridgeHub.TAG, "local alarm suppressed: the fork rang");
                return;
            case SUPPRESSED_PHONE:
                Log.i(BridgeHub.TAG, "local alarm suppressed: the phone already notified (ring)");
                return;
            default:
                break;
        }
        Log.i(BridgeHub.TAG, "local alarm: no ring from the phone in " + GRACE_MS + " ms, the local one rings");
        AlarmWake.hold(c);
        if (AlarmFork.enabled(c) && AlarmFork.ringLocalIfFree(c, r.t > 0 ? r.t : System.currentTimeMillis())) {
            return;
        }
        // Without the fork, while it belongs to a phone alert, or if it does not start: the bridge's own ringer.
        AlarmRinger.start(c, false, null, 0, null, true);
    }

    /** Records an {@code alarm/ring}, under the lock that {@link #onFire} reads it with. */
    private static synchronized void recordPhoneRing(Context c, long now) {
        AlarmCore.State s = load(c);
        AlarmCore.phoneRing(s, now);
        save(c, s);
    }

    /**
     * {@code alarm/ring} from the phone. {@code postTime} is the ring's own time (the Clock
     * notification's post time, 0 if the phone did not send it). It is used for the fork's alert
     * rather than the saved slot, which a newer {@code alarm/next} may already have moved to the
     * next occurrence. {@code ring} is the phone's name for this ring (0 from an older phone bridge),
     * sent back with the user's action ({@link #ringRef}).
     */
    static void onPhoneRing(final Context c, final String id, final long ring, final String label,
                            final boolean canSnooze, long postTime) {
        if (!syncEnabled(c)) {
            Log.i(BridgeHub.TAG, "alarm/ring ignored: alarm sync is off");
            return;
        }
        // Before the ring is recorded: from then on the local alarm no longer covers this ring.
        AlarmWake.hold(c);
        final long now = System.currentTimeMillis();
        final long ts = postTime > 0 ? postTime : prefs(c).getLong(K_T, now);
        recordPhoneRing(c, now);
        Log.i(BridgeHub.TAG, "alarm/ring id=" + id + " canSnooze=" + canSnooze);
        if (AlarmFork.enabled(c)) {
            // A copy of this alarm in Samsung's own Alarm app would take the audio focus and
            // silence the fork: it is dismissed around the fork's ring.
            SamsungAlarm.onForkRing(c, now, new Runnable() {
                @Override public void run() {
                    // Same lock as AlarmFork.stop: a stop from the phone either lands before the
                    // check or finds the fork ringing and stops it.
                    synchronized (AlarmFork.class) {
                        if (AlarmFork.stoppedAt() >= now) {
                            Log.i(BridgeHub.TAG, "alarm/ring id=" + id + ": the phone stopped before the fork rang");
                            return;
                        }
                        if (!syncEnabled(c)) {
                            Log.i(BridgeHub.TAG, "alarm/ring id=" + id + ": alarm sync was turned off before the fork rang");
                            return;
                        }
                        if (!AlarmFork.ring(c, id, ring, label, canSnooze, ts)) {
                            AlarmRinger.start(c, true, id, ring, label, canSnooze);
                        }
                    }
                }
            });
            return;
        }
        AlarmRinger.start(c, true, id, ring, label, canSnooze);
    }

    /** The body of {@code alarm/snooze|dismiss}: the Clock reuses ids, so it names the ring too. */
    static org.json.JSONObject ringRef(String id, long ring) {
        return ring == 0 ? BridgeHub.obj("id", id) : BridgeHub.obj("id", id, "ring", ring);
    }

    /** {@code alarm/stop} from the phone. */
    static void onPhoneStop(Context c, String id) {
        Log.i(BridgeHub.TAG, "alarm/stop id=" + id);
        long ringAt = prefs(c).getLong(K_RING_AT, 0);
        boolean recentRing = ringAt > 0 && System.currentTimeMillis() - ringAt < SamsungAlarm.USAGE_LOOKBACK_MS;
        // Without a recent ring there is nothing to stop, and so no reason to keep the watch awake.
        if (recentRing) AlarmWake.hold(c);
        AlarmFork.stop(c, id);
        AlarmRinger.stopFromPhone(c, id);
        // A copy of this alarm in Samsung's own Alarm app would keep ringing otherwise.
        if (syncEnabled(c) && recentRing) {
            SamsungAlarm.dismissDuplicate(c, ringAt);
        }
    }

    /**
     * Snooze an alarm that rang only locally (no ring from the phone). It is kept apart from the
     * phone's alarm, so a later {@code alarm/next} does not replace it. {@code ring} names that ring
     * ({@link AlarmCore#snooze}).
     */
    static synchronized void snoozeLocal(Context c, long ring) {
        if (!syncEnabled(c)) return;
        AlarmCore.State s = load(c);
        if (!AlarmCore.snooze(s, ring, System.currentTimeMillis())) {
            Log.i(BridgeHub.TAG, "local alarm: Snooze of an older ring ignored, a newer one is snoozed");
            return;
        }
        save(c, s);
        Log.i(BridgeHub.TAG, "local alarm snoozed " + (SNOOZE_MS / 60000) + " min");
        arm(c, s);
    }

    private static Intent fireBase(Context c) {
        return new Intent(BridgeAlarmReceiver.ACTION_FIRE).setClass(c, BridgeAlarmReceiver.class);
    }

    /** The fire intent, carrying the fire time it is armed for (extras do not change its identity). */
    private static PendingIntent fireIntent(Context c, int rc, long fire) {
        return PendingIntent.getBroadcast(c, rc, fireBase(c).putExtra(EXTRA_FIRE, fire),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent showIntent(Context c) {
        Intent i = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(c, 2, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
