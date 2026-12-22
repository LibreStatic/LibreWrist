package shminterop.shmbridge.watch;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import org.json.JSONObject;

import java.util.Calendar;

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
    static final ComponentName LINK_ACTIVITY =
            new ComponentName(FORK_PKG, "shminterop.shmbridge.alarm.LinkActivity");

    /** Id of the phone alarm associated with the fork's ring in progress. */
    static volatile String phoneId;
    /** Instant at which the ring was sent to the fork. */
    static volatile long ringAt;
    /**
     * Instant at which a phone ring (one with an id) was sent to the fork. The fallback alarm's
     * coverage reads only this: the watch's own fallback and snooze rings belong to other occurrences.
     */
    static volatile long phoneRingAt;
    /** The fork's ring in progress is the bridge's own fallback alarm (no phone id). */
    static volatile boolean localRing;
    /** The fork is ringing: set on ring, cleared on stop and on the user's dismiss or snooze. */
    private static volatile boolean ringing;
    /** Arguments of the last ring, to ring again after {@link #pause}. */
    private static volatile String lastId, lastLabel;
    private static volatile boolean lastCanSnooze;
    private static volatile long lastTs;
    /** Last {@link #stop}: a ring that the bridge delays is not started after it. */
    static volatile long stoppedAt;
    /** Last stop actually sent to the fork (see {@link #freeForLocal}). */
    private static volatile long stopSentAt;
    /** The fork applies a stop up to 2 s after its last start: a newer start in that time could be stopped too. */
    private static final long STOP_SETTLE_MS = 2500;
    /** Until then the fork's actions are ignored: the bridge stopped it on purpose ({@link #pause}). */
    private static volatile long quietUntil;
    /** The dismiss that follows {@link #pause} has not arrived yet: only that one is ignored. */
    private static volatile boolean quietDismissPending;
    /** The fork's dismiss after a stop arrives within this time. */
    private static final long QUIET_MS = 3000;

    private AlarmFork() {}

    // ---- coverage -----------------------------------------------------------------------

    /**
     * For the own fallback alarm: has the fork already rung (or is it ringing) a phone ring for
     * {@code t}? If a phone ring was sent to the fork at an instant close to {@code t}, the local
     * alarm is suppressed. The watch's own rings do not count: they belong to other occurrences.
     */
    static boolean coveredByFork(long t) {
        long ra = phoneRingAt;
        return ra > 0 && ra >= t - 60_000L;
    }

    /**
     * Whether the bridge's own fallback ring may use the fork. Not while the fork shows a phone
     * alert: the fork has one alert, and taking it over would leave that phone alarm's later stop and
     * the user's Snooze or Dismiss on it applied to the watch's ring. Not right after a stop either,
     * which the fork may still apply to a newer start. {@link AlarmRinger} rings instead; its
     * actions and stops have their own origin and id.
     */
    private static boolean freeForLocal() {
        if (ringing && phoneId != null) return false;
        return System.currentTimeMillis() - stopSentAt >= STOP_SETTLE_MS;
    }

    /**
     * Rings the bridge's own fallback alarm in the fork if {@link #freeForLocal}, under the lock of
     * {@link #stop}. Returns false when the fork is not free and nothing was sent.
     */
    static synchronized boolean ringLocalIfFree(Context c, long ts) {
        if (!freeForLocal()) return false;
        ring(c, null, null, true, ts);
        return true;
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
     * @param label alarm label (null -> localized {@code alarm_title})
     * @param canSnooze whether the alarm can be snoozed
     * @param ts    fire instant (epoch ms)
     */
    static void ring(Context c, String id, String label, boolean canSnooze, long ts) {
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

            Intent i = new Intent()
                    .setComponent(LINK_ACTIVITY)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("path", "/c_alarm/started")
                    .putExtra("data", wrapper.toString());
            c.startActivity(i);

            phoneId = id;
            localRing = id == null;
            ringAt = System.currentTimeMillis();
            if (id != null) phoneRingAt = ringAt;
            ringing = true;
            lastId = id;
            lastLabel = label;
            lastCanSnooze = canSnooze;
            lastTs = ts;
            Log.i(BridgeHub.TAG, "fork: ring id=" + id);
        } catch (Exception e) {
            Log.w(BridgeHub.TAG, "fork: ring failed: " + e);
        }
    }

    /**
     * Sends {@code /c_alarm/front} to the fork: brings its ringing alert back on top (another app,
     * e.g. Samsung's Alarm app after a dismiss, covered it). Does nothing when no ring is active.
     */
    static void front(Context c) {
        if (!ringing) return;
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
     * alert is then the watch's own ring or another phone alarm's. A delayed ring started before the
     * stop is still cancelled ({@link #stoppedAt}).
     */
    static synchronized void stop(Context c, String id) {
        stoppedAt = System.currentTimeMillis();
        if (id != null && !id.isEmpty()) {
            String owner = phoneId;
            if (ringing && owner == null && localRing) {
                Log.i(BridgeHub.TAG, "fork: alarm/stop id=" + id + " kept off the watch's own ring");
                return;
            }
            if (owner != null && !owner.equals(id)) {
                Log.i(BridgeHub.TAG, "fork: alarm/stop for another id (" + id + "), ignored");
                return;
            }
        }
        ringing = false;
        stopSentAt = stoppedAt;
        sendStop(c, id);
    }

    static boolean isRinging() { return ringing; }

    /**
     * Stops the fork's alert for a moment without ending the ring, so a copy in Samsung's Alarm app
     * that rings behind it gets its alert screen (see {@link SamsungAlarm#onForkRing}). The fork's
     * dismiss that follows the stop is not forwarded to the phone.
     */
    static void pause(Context c) {
        quietDismissPending = true;
        quietUntil = System.currentTimeMillis() + QUIET_MS;
        Log.i(BridgeHub.TAG, "fork: pause");
        sendStop(c, phoneId);
    }

    /** Rings the fork again after {@link #pause}, unless the ring ended meanwhile. */
    static synchronized void resume(Context c) {
        if (!ringing) {
            Log.i(BridgeHub.TAG, "fork: not resumed, the ring ended");
            return;
        }
        if (!AlarmMirror.syncEnabled(c)) {
            ringing = false;
            Log.i(BridgeHub.TAG, "fork: not resumed, alarm sync was turned off");
            return;
        }
        Log.i(BridgeHub.TAG, "fork: resume");
        // Same ring: keep the instant it was first sent, which the fallback alarm's coverage reads.
        long ra = ringAt, pra = phoneRingAt;
        ring(c, lastId, lastLabel, lastCanSnooze, lastTs);
        if (ra > 0) ringAt = ra;
        if (pra > 0) phoneRingAt = pra;
    }

    private static void sendStop(Context c, String id) {
        try {
            Intent i = new Intent(ACTION_IN)
                    .setPackage(FORK_PKG)
                    .putExtra("path", "/c_alarm/stopped")
                    .putExtra("data", "");
            c.sendBroadcast(i, PERM);
            Log.i(BridgeHub.TAG, "fork: stop id=" + id);
        } catch (Exception e) {
            Log.w(BridgeHub.TAG, "fork: stop failed: " + e);
        }
    }

    // ---- fork -> phone ------------------------------------------------------------------

    /**
     * Receives an action from the fork (broadcast {@link #ACTION_OUT}). Translates
     * {@code /w_alarm/dismiss} and {@code /w_alarm/snooze} into messages to the phone.
     */
    static void onForkAction(Context c, String path, String data) {
        boolean userAction = "/w_alarm/dismiss".equals(path) || "/w_alarm/snooze".equals(path);
        if (System.currentTimeMillis() < quietUntil && (!userAction || quietDismissPending)) {
            // Only the fork's own dismiss after the pause is dropped: a dismiss or snooze on the
            // resumed alert is the user's and goes to the phone.
            if (userAction) quietDismissPending = false;
            Log.i(BridgeHub.TAG, "fork: " + path + " ignored, the bridge stopped the fork");
            return;
        }
        if (userAction) ringing = false;
        String pid = phoneId;
        if (pid == null) {
            if (localRing) {
                // The bridge's own fallback alarm: there is no phone alarm to control.
                localRing = false;
                if ("/w_alarm/snooze".equals(path)) AlarmMirror.snoozeLocal(c);
                Log.i(BridgeHub.TAG, "fork: " + path + " on the local alarm");
                return;
            }
            Log.i(BridgeHub.TAG, "fork: action " + path + " with no active ring, ignored");
            return;
        }
        if ("/w_alarm/dismiss".equals(path)) {
            BridgeHub.get(c).send("alarm/dismiss", BridgeHub.obj("id", pid));
            phoneId = null;
            Log.i(BridgeHub.TAG, "fork: dismiss -> phone id=" + pid);
        } else if ("/w_alarm/snooze".equals(path)) {
            BridgeHub.get(c).send("alarm/snooze", BridgeHub.obj("id", pid));
            Log.i(BridgeHub.TAG, "fork: snooze -> phone id=" + pid);
        } else {
            Log.i(BridgeHub.TAG, "fork: unknown action path=" + path);
        }
    }
}
