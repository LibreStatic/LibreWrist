package shminterop.shmbridge.watch;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import org.json.JSONObject;

import shminterop.shmbridge.common.ForkOwner;

import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Phone alarm in the fork of Samsung's Alarm app
 * ({@code shminterop.shmbridge.alarm}), through direct intents to {@code LinkActivity} and
 * {@code LinkReceiver}. The fork understands {@code /c_alarm/*} paths (companion -> fork) and
 * replies with {@code /w_alarm/*} broadcasts (fork -> companion).
 *
 * <p>Both directions are protected by the signature permission
 * {@code shminterop.shmbridge.permission.ALARM_LINK} (same keystore).</p>
 *
 * <p>Requirement (adb, once): BAL exemption ({@code appops set shminterop.shmbridge.watch
 * SYSTEM_ALERT_WINDOW allow}) to open {@code LinkActivity} from the background.</p>
 */
final class AlarmFork {

    static final String FORK_PKG = "shminterop.shmbridge.alarm";
    static final String PERM = "shminterop.shmbridge.permission.ALARM_LINK";
    static final String ACTION_IN = "shminterop.shmbridge.alarm.IN";
    static final String ACTION_OUT = "shminterop.shmbridge.alarm.OUT";
    /** Long extra: the alert's name, sent with {@code /c_alarm/started} and echoed in the fork's actions. */
    static final String EXTRA_ALERT = "alert";
    /**
     * Long extra: this start, sent with {@code /c_alarm/started} and named in {@code /w_alarm/failed};
     * with {@code /c_alarm/stopped}, the start to end, so a late stop never ends a newer alert.
     */
    static final String EXTRA_START = "start";
    static final ComponentName LINK_ACTIVITY =
            new ComponentName(FORK_PKG, "shminterop.shmbridge.alarm.LinkActivity");

    /** Owner of the fork's alert (nobody, the watch's own ring or one phone alarm) and its instants. */
    private static final ForkOwner OWNER = new ForkOwner();
    /** Arguments of a ring. */
    private static final class Ring {
        final String id, label;
        final boolean canSnooze;
        final long ring, ts, alert;

        Ring(String id, long ring, String label, boolean canSnooze, long ts, long alert) {
            this.id = id;
            this.ring = ring;
            this.label = label;
            this.canSnooze = canSnooze;
            this.ts = ts;
            this.alert = alert;
        }
    }

    /**
     * The rings {@link ForkOwner} may still know, by alert name: to ring the current one again after
     * {@link #pause}, and one that failed in {@link AlarmRinger}. Guarded by the class lock.
     */
    private static final Map<Long, Ring> RINGS = new LinkedHashMap<Long, Ring>() {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Ring> e) { return size() > 16; }
    };
    /** Until then the fork's actions are ignored: the bridge stopped it on purpose ({@link #pause}). */
    private static volatile long quietUntil;
    /** The dismiss that follows {@link #pause} has not arrived yet: only that one is ignored. */
    private static volatile boolean quietDismissPending;
    /** The fork's dismiss after a stop arrives within this time. */
    private static final long QUIET_MS = 3000;

    private AlarmFork() {}

    // ---- owner ------------------------------------------------------------------------

    /**
     * When the fork last rang a phone ring (one with an id). The fallback alarm's coverage reads
     * only this: the watch's own fallback and snooze rings belong to other occurrences.
     */
    static long phoneRingAt() { return OWNER.phoneRingAt(); }

    /** The last phone {@code alarm/stop}: a ring that the bridge delays is not started after it. */
    static long stoppedAt() { return OWNER.stoppedAt(); }

    /**
     * Rings the bridge's own fallback alarm in the fork if {@link ForkOwner#freeForLocal}, under the
     * lock of {@link #stop}. Returns false when the fork is not free or its start failed:
     * {@link AlarmRinger} rings instead, whose actions and stops have their own origin and id.
     */
    static synchronized boolean ringLocalIfFree(Context c, long ts) {
        if (!OWNER.freeForLocal(System.currentTimeMillis())) return false;
        return ring(c, null, 0, null, true, ts);
    }

    // ---- enablement ---------------------------------------------------------------------

    /**
     * The integration is active: fork installed and BAL exemption
     * ({@code SYSTEM_ALERT_WINDOW}) to open {@code LinkActivity} from the background.
     */
    static boolean enabled(Context c) {
        try {
            c.getPackageManager().getPackageInfo(FORK_PKG, 0);
        } catch (Exception e) {
            return false;
        }
        try {
            android.app.AppOpsManager ops = c.getSystemService(android.app.AppOpsManager.class);
            return ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                    android.os.Process.myUid(), c.getPackageName())
                    == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    // ---- phone -> fork ------------------------------------------------------------------

    /**
     * Sends {@code /c_alarm/started} to the fork: the phone alarm started ringing.
     *
     * @param id    phone alarm id (string, hashed to int for alarmItem)
     * @param ring  the phone's name for this ring of the id (0: not named)
     * @param label alarm label (null -> localized {@code alarm_title})
     * @param canSnooze whether the alarm can be snoozed
     * @param ts    fire instant (epoch ms)
     * @return false when the start could not be handed to the fork: nothing rings there
     */
    static synchronized boolean ring(Context c, String id, long ring, String label, boolean canSnooze, long ts) {
        return ring(c, new Ring(id, ring, label, canSnooze, ts, OWNER.nextAlert(id, ring, System.currentTimeMillis())));
    }

    private static boolean ring(Context c, Ring r) {
        String id = r.id, label = r.label;
        boolean canSnooze = r.canSnooze;
        long ts = r.ts;
        try {
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(ts);
            int h = cal.get(Calendar.HOUR_OF_DAY);
            int m = cal.get(Calendar.MINUTE);
            int alarmTime = h * 100 + m;

            JSONObject item = new JSONObject();
            item.put("id", id == null ? 0 : id.hashCode());
            item.put("alarmName", label != null ? label : CallMirror.str(c, "alarm_title"));
            item.put("alarmTime", alarmTime);
            item.put("bedAlarmTime", -1);
            item.put("active", 1);
            item.put("snz", canSnooze ? 1 : 0);
            item.put("alertTime", ts);
            // Snooze fields as AlarmWatch reads them (o2.c): the snooze button is hidden when
            // snz == 0 or snzCount == 0 (snzCount works as "snoozes left", 1 = last ring);
            // snzDuration >= 1000 is a custom duration in minutes (1000 + min); snzRepeat is an
            // index + 2 into {3, 5, forever}. The phone's Clock app governs the real snooze.
            // CAlarmService times the alert out at second 58 of the alert minute while snoozes
            // are left, and at minute + 4 (about 5 min) on the last ring. snzCount = 1 takes the
            // long timeout and keeps the snooze button, so the fork keeps ringing while the phone
            // does (Google Clock rings for minutes, not 58 s); alarm/stop ends it earlier.
            item.put("snzDuration", 1000 + (int) (AlarmMirror.SNOOZE_MS / 60_000L));
            item.put("snzRepeat", 4);
            item.put("snzCount", canSnooze ? 1 : 0);
            item.put("alarmSoundType", 0);
            item.put("dailyBr", 1);
            item.put("rep", 1);
            item.put("order", 0);
            item.put("currentTime", System.currentTimeMillis());
            item.put("group_id", 0);

            JSONObject wrapper = new JSONObject();
            wrapper.put("alarmItem", item.toString());
            wrapper.put("wearingState", true);

            // The fork names this alert in the user's action (EXTRA_ALERT), which can reach the
            // bridge after the next ring took the fork. The owner changes only once the start was
            // handed over, so a failed start leaves the alert that is still showing as it was.
            long start = OWNER.nextStart(System.currentTimeMillis());
            Intent i = new Intent()
                    .setComponent(LINK_ACTIVITY)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("path", "/c_alarm/started")
                    .putExtra("data", wrapper.toString())
                    .putExtra(EXTRA_ALERT, r.alert)
                    .putExtra(EXTRA_START, start);
            c.startActivity(i);
            OWNER.rang(id, r.ring, System.currentTimeMillis(), r.alert, start);
            RINGS.remove(r.alert); // a replay is again the newest
            RINGS.put(r.alert, r);
            Log.i(BridgeHub.TAG, "fork: ring id=" + id);
            return true;
        } catch (Exception e) {
            Log.w(BridgeHub.TAG, "fork: ring failed: " + e);
            return false;
        }
    }

    /**
     * Sends {@code /c_alarm/front} to the fork: brings its ringing alert back on top (another app,
     * e.g. Samsung's Alarm app after a dismiss, covered it). Does nothing when no ring is active.
     */
    static void front(Context c) {
        if (!OWNER.ringing()) return;
        try {
            c.startActivity(new Intent()
                    .setComponent(LINK_ACTIVITY)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("path", "/c_alarm/front"));
            Log.i(BridgeHub.TAG, "fork: front");
        } catch (Exception e) {
            Log.w(BridgeHub.TAG, "fork: front failed: " + e);
        }
    }

    /**
     * Sends {@code /c_alarm/stopped} to the fork: the phone alarm stopped ringing. A stop for a phone
     * alarm the fork no longer rings is not sent, as in {@link AlarmRinger#stopFromPhone}: the fork's
     * alert is then the watch's own ring or another phone alarm's ({@link ForkOwner#stop}). A delayed
     * ring started before the stop is still cancelled ({@link #stoppedAt}).
     */
    static synchronized void stop(Context c, String id) {
        switch (OWNER.stop(id, System.currentTimeMillis())) {
            case KEPT_LOCAL:
                Log.i(BridgeHub.TAG, "fork: alarm/stop id=" + id + " kept off the watch's own ring");
                return;
            case OTHER_ID:
                Log.i(BridgeHub.TAG, "fork: alarm/stop for another id (" + id + "), ignored");
                return;
            default:
                sendStop(c, id);
        }
    }

    static boolean isRinging() { return OWNER.ringing(); }

    /**
     * Stops the fork's alert for a moment without ending the ring, so a copy in Samsung's Alarm app
     * that rings behind it gets its alert screen (see {@link SamsungAlarm#onForkRing}). The fork's
     * dismiss that follows the stop is not forwarded to the phone.
     */
    static void pause(Context c) {
        quietDismissPending = true;
        quietUntil = System.currentTimeMillis() + QUIET_MS;
        OWNER.paused();
        Log.i(BridgeHub.TAG, "fork: pause");
        sendStop(c, OWNER.phoneId());
    }

    /** Rings the fork again after {@link #pause}, unless the ring ended meanwhile. */
    static synchronized void resume(Context c) {
        if (!OWNER.ringing()) {
            Log.i(BridgeHub.TAG, "fork: not resumed, the ring ended");
            return;
        }
        if (!AlarmMirror.syncEnabled(c)) {
            OWNER.ended();
            Log.i(BridgeHub.TAG, "fork: not resumed, alarm sync was turned off");
            return;
        }
        Log.i(BridgeHub.TAG, "fork: resume");
        // Same ring: keep the instant it was first sent, which the fallback alarm's coverage reads.
        long ra = OWNER.ringAt(), pra = OWNER.phoneRingAt();
        Ring r = RINGS.get(OWNER.alert());
        if (r != null && ring(c, r)) {
            OWNER.rangAgain(ra, pra);
        } else {
            OWNER.ended();
            ringInstead(c, r);
        }
    }

    private static void sendStop(Context c, String id) {
        try {
            Intent i = new Intent(ACTION_IN)
                    .setPackage(FORK_PKG)
                    .putExtra("path", "/c_alarm/stopped")
                    .putExtra("data", "")
                    .putExtra(EXTRA_START, OWNER.start());
            c.sendBroadcast(i, PERM);
            Log.i(BridgeHub.TAG, "fork: stop id=" + id);
        } catch (Exception e) {
            Log.w(BridgeHub.TAG, "fork: stop failed: " + e);
        }
    }

    // ---- fork -> phone ------------------------------------------------------------------

    /**
     * The fork could not ring after {@code start} was handed over: the alert it replaced is still the
     * one showing, and gets the stop the phone sent meanwhile. The ring that failed, if still wanted,
     * goes to {@link AlarmRinger}.
     */
    static synchronized void startFailed(Context c, long start) {
        Log.w(BridgeHub.TAG, "fork: start " + start + " failed in the fork");
        Ring failed = RINGS.get(OWNER.alert());
        ForkOwner.Failed f = OWNER.startFailed(start, System.currentTimeMillis());
        if (f.sendStop) sendStop(c, OWNER.phoneId());
        if (f.ringInstead) ringInstead(c, failed);
    }

    /** The bridge's own ringer rings what the fork could not; its actions and stops have their own origin and id. */
    private static void ringInstead(Context c, Ring r) {
        if (r != null && AlarmMirror.syncEnabled(c)) AlarmRinger.start(c, r.id != null, r.id, r.ring, r.label, r.canSnooze);
    }

    /**
     * Receives an action from the fork (broadcast {@link #ACTION_OUT}). Translates
     * {@code /w_alarm/dismiss} and {@code /w_alarm/snooze} into messages to the phone.
     */
    static void onForkAction(Context c, String path, String data, long alert) {
        boolean userAction = "/w_alarm/dismiss".equals(path) || "/w_alarm/snooze".equals(path);
        if (System.currentTimeMillis() < quietUntil && (!userAction || quietDismissPending)) {
            // Only the fork's own dismiss after the pause is dropped: a dismiss or snooze on the
            // resumed alert is the user's and goes to the phone.
            if (userAction) quietDismissPending = false;
            Log.i(BridgeHub.TAG, "fork: " + path + " ignored, the bridge stopped the fork");
            return;
        }
        if (!userAction) {
            Log.i(BridgeHub.TAG, "fork: unknown action path=" + path);
            return;
        }
        boolean snooze = "/w_alarm/snooze".equals(path);
        ForkOwner.Action a = OWNER.userAction(snooze, alert);
        switch (a.route) {
            case LOCAL:
                // The bridge's own fallback alarm: there is no phone alarm to control.
                if (snooze) AlarmMirror.snoozeLocal(c);
                Log.i(BridgeHub.TAG, "fork: " + path + " on the local alarm");
                return;
            case PHONE:
                BridgeHub.get(c).send(snooze ? "alarm/snooze" : "alarm/dismiss", AlarmMirror.ringRef(a.id, a.ring));
                Log.i(BridgeHub.TAG, "fork: " + (snooze ? "snooze" : "dismiss") + " -> phone id=" + a.id);
                return;
            default:
                Log.i(BridgeHub.TAG, "fork: action " + path + " with no active ring, ignored");
        }
    }
}
