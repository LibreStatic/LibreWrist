package shminterop.shmbridge.alarm;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.Vibrator;
import android.util.Log;

import org.json.JSONObject;

import java.lang.reflect.Field;

/**
 * Transport of the Samsung Alarm app fork: replaces the Wear (GMS) data layer with
 * intents to the watch bridge app ({@code shminterop.shmbridge.watch}).
 *
 * <p>Input: the same {@code /c_alarm/*} messages the Samsung phone sends to the watch
 * ({@code started}, {@code stopped}, {@code muted}, {@code snoozeChanged}), with the same
 * JSON body. They are handled like {@code AlarmSyncService.onMessageReceived} in the original app.
 * Output: what the app sends to the phone ({@code /w_alarm/dismiss}, {@code /w_alarm/snooze},
 * ...) goes out as a broadcast to the bridge.</p>
 *
 * <p>The app's internal classes are obfuscated; the names below correspond to
 * AlarmWatch 1.3.05.5 and the build script verifies that they still exist.</p>
 */
public final class Link {

    static final String TAG = "SHMBridgeAlarm";
    public static final String PERM = "shminterop.shmbridge.permission.ALARM_LINK";
    static final String BRIDGE_PKG = "shminterop.shmbridge.watch";
    static final String ACTION_OUT = "shminterop.shmbridge.alarm.OUT";
    static final String EXTRA_PATH = "path";
    static final String EXTRA_DATA = "data";
    /** Long extra: the bridge's name for the alert it starts, echoed in what the app sends back. */
    static final String EXTRA_ALERT = "alert";
    /**
     * Long extra: the bridge's name for one start (a replay starts the same alert again), echoed in
     * {@link #PATH_FAILED}; in a {@code stopped}, the last start of the alert it ends.
     */
    static final String EXTRA_START = "start";
    /** Tells the bridge that the named start did not go through (not one of Samsung's paths). */
    static final String PATH_FAILED = "/w_alarm/failed";

    // AlarmWatch 1.3.05.5 (obfuscated)
    private static final String JSON_MODEL = "o2.b";          // a(String) -> o2.c (alarmItem)
    private static final String LOCAL_BCAST = "k0.b";         // a(Context) -> k0.b; c(Intent)
    private static final String SYNC_SERVICE = "com.samsung.android.watch.alarm.service.AlarmSyncService"; // m: start of the last "started"
    private static final String C_ALARM_SERVICE = "com.samsung.android.watch.alarm.viewmodel.CAlarmService";
    private static final String PFX = "com.samsung.android.watch.alarm.";
    private static final String ALERT_ACTIVITY = PFX + "activity.CAlarmAlertActivity";

    /** The notification that leads back to the ringing alert (see {@link #showEntry}). */
    private static final String ENTRY_CHANNEL = "shmbridge_ringing";
    private static final int ENTRY_ID = 1;
    /** Longer than the app lets an alert ring (about 5 min): for a process that died without {@link #ended}. */
    private static final long ENTRY_MAX_MS = 10 * 60_000L;

    private static final Handler sHandler = new Handler(Looper.getMainLooper());
    private static Runnable sKillRunnable;
    /** The alert of the last start: the user's action names it, a stop only ends the start it names. */
    private static final ShownAlert sShown = new ShownAlert();

    private Link() {}

    /**
     * Dispatches an incoming message. {@code alert} and {@code start} name the alert and the start of
     * a {@code started}, or the ones a {@code stopped} ends (0 otherwise); {@code done} is called when finished (for goAsync).
     */
    static void dispatch(Context c, String path, String data, long alert, long start, Runnable done) {
        Log.i(TAG, "in " + path);
        try {
            switch (path) {
                case "/c_alarm/started":
                    if (!sShown.mayStart(alert, start)) {
                        Log.i(TAG, "start " + start + " was already stopped or replaced");
                        if (sShown.skipped(alert)) outFailed(c, alert, start);
                        break;
                    }
                    cancelPendingKill();
                    try {
                        started(c, data);
                        // Only a start that went through replaces the alert the user may still act on.
                        sShown.started(alert, start);
                        showEntry(c, data);
                    } catch (Exception e) {
                        Log.e(TAG, "start failed", e);
                        // The bridge already gave the alert to this ring: it takes that back. A replay
                        // of the alert already showing changed nothing.
                        if (sShown.failed(alert, start)) outFailed(c, alert, start);
                    }
                    break;
                case "/c_alarm/stopped": {
                    long delay = getLastStarted() + 2000 - System.currentTimeMillis();
                    Runnable r = () -> {
                        // Asked now, not on arrival: a newer alert may show by the time this runs.
                        if (!sShown.stop(alert, start)) {
                            Log.i(TAG, "stop of start " + start + ": another alert shows, kept");
                            done.run();
                            return;
                        }
                        hideEntry(c);
                        try { local(c, new Intent(PFX + "C_ACTION_ALARM_COMMON_STOP_ALERT_AND_SERVICE")); }
                        catch (Exception e) { Log.e(TAG, "stop local", e); }
                        try { local(c, new Intent(PFX + "C_ACTION_LOCAL_ALARM_STOP_ALERT_SERVICE")); }
                        catch (Exception e) { Log.e(TAG, "stop alert svc", e); }
                        killAlarm(c);
                        done.run();
                    };
                    if (delay > 0) {
                        new Handler(Looper.getMainLooper()).postDelayed(r, delay);
                        return;
                    }
                    r.run();
                    return;
                }
                case "/c_alarm/muted":
                    local(c, new Intent(PFX + "C_ACTION_LOCAL_ALARM_MUTE"));
                    break;
                case "/c_alarm/snoozeChanged":
                    local(c, new Intent(PFX + "C_ACTION_LOCAL_ALARM_SNOOZE_CHANGED")
                            .putExtra("dynamicSnoozeDuration", data));
                    break;
                case "/c_alarm/front":
                    front(c);
                    break;
                default:
                    Log.w(TAG, "unknown path " + path);
            }
        } catch (Exception e) {
            Log.e(TAG, "dispatch " + path, e);
        }
        done.run();
    }

    private static void started(Context c, String data) throws Exception {
        JSONObject o = new JSONObject(data);
        String item = o.getString("alarmItem");
        boolean wearing = o.optBoolean("wearingState", true);
        setLastStarted(System.currentTimeMillis());
        Object model = Class.forName(JSON_MODEL).getMethod("a", String.class).invoke(null, item);
        byte[] bytes = (byte[]) model.getClass().getMethod("f").invoke(model);
        Intent i = new Intent().setClassName(c, C_ALARM_SERVICE)
                .putExtra(PFX + "ALARM_DATA", bytes)
                .putExtra(PFX + "WEARING_STATE", wearing);
        c.startForegroundService(i);
        Log.i(TAG, "CAlarmService started");
    }

    /**
     * Posts a silent notification that opens the ringing alert. Another app can cover the alert (the
     * call screen, then the watch face after Home), which is excluded from recents, and the app's own
     * foreground notification has no icon, so without this one the alarm rings with no way back to it.
     */
    private static void showEntry(Context c, String data) {
        try {
            CharSequence app = c.getApplicationInfo().loadLabel(c.getPackageManager());
            String label = new JSONObject(new JSONObject(data).getString("alarmItem")).optString("alarmName");
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            nm.createNotificationChannel(
                    new NotificationChannel(ENTRY_CHANNEL, app, NotificationManager.IMPORTANCE_LOW));
            PendingIntent open = PendingIntent.getActivity(c, 0,
                    new Intent(c, LinkActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            .putExtra(EXTRA_PATH, "/c_alarm/front"),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nm.notify(ENTRY_CHANNEL, ENTRY_ID, new Notification.Builder(c, ENTRY_CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setContentTitle(label.isEmpty() ? app : label)
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setOngoing(true)
                    .setLocalOnly(true)
                    .setTimeoutAfter(ENTRY_MAX_MS)
                    .setContentIntent(open)
                    .build());
        } catch (Exception e) {
            // The alert rings without it.
            Log.w(TAG, "ringing notification", e);
        }
    }

    private static void hideEntry(Context c) {
        try {
            c.getSystemService(NotificationManager.class).cancel(ENTRY_CHANNEL, ENTRY_ID);
        } catch (Exception e) {
            Log.w(TAG, "ringing notification", e);
        }
    }

    /**
     * Called from the {@code onDestroy} of the app's alert services: the alert ended, maybe by its own
     * timeout, which nothing else reports. A newer alert that already started keeps its notification.
     */
    public static void ended(Context c) {
        if (!alertRunning(c)) hideEntry(c);
    }

    /** Whether the alert service runs or was asked to start (a service being destroyed is not listed). */
    @SuppressWarnings("deprecation")
    private static boolean alertRunning(Context c) {
        try {
            android.app.ActivityManager am = c.getSystemService(android.app.ActivityManager.class);
            for (android.app.ActivityManager.RunningServiceInfo s : am.getRunningServices(Integer.MAX_VALUE)) {
                if (C_ALARM_SERVICE.equals(s.service.getClassName())) return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "running services", e);
        }
        return false;
    }

    /**
     * Brings the ringing alert back on top when something covered it and it keeps ringing out of
     * sight: a call, the watch face after Home, or Samsung's Alarm app, which opens when the user
     * dismisses a copy there. The alert is singleInstance and excluded from recents, so
     * getAppTasks() does not list it; getRunningTasks() still returns the caller's own tasks.
     * Starting the activity again brings the existing instance to the front (a new one is never
     * created: it is only started when it is already running). Runs inside LinkActivity, which is
     * in the foreground, so the start is allowed.
     */
    @SuppressWarnings("deprecation")
    private static void front(Context c) {
        android.app.ActivityManager am = c.getSystemService(android.app.ActivityManager.class);
        for (android.app.ActivityManager.RunningTaskInfo t : am.getRunningTasks(20)) {
            android.content.ComponentName top = t.topActivity;
            if (top != null && ALERT_ACTIVITY.equals(top.getClassName())) {
                c.startActivity(new Intent().setComponent(top).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                Log.i(TAG, "front: alert brought to the front");
                return;
            }
        }
        // Without a screen the alert may still ring (it is only starting): the notification stays then.
        if (alertRunning(c)) {
            Log.i(TAG, "front: the alert has no screen yet");
            return;
        }
        hideEntry(c);
        Log.i(TAG, "front: no alert running");
    }

    private static void local(Context c, Intent i) throws Exception {
        Class<?> k = Class.forName(LOCAL_BCAST);
        Object lbm = k.getMethod("a", Context.class).invoke(null, c);
        k.getMethod("c", Intent.class).invoke(lbm, i);
    }

    private static long getLastStarted() {
        try {
            return syncField().getLong(null);
        } catch (Exception e) {
            return -1;
        }
    }

    private static void setLastStarted(long t) {
        try {
            syncField().setLong(null, t);
        } catch (Exception ignored) {}
    }

    private static Field syncField() throws Exception {
        Field f = Class.forName(SYNC_SERVICE).getField("m");
        f.setAccessible(true);
        return f;
    }

    private static void cancelPendingKill() {
        if (sKillRunnable != null) {
            sHandler.removeCallbacks(sKillRunnable);
            sKillRunnable = null;
        }
    }

    private static void killAlarm(Context c) {
        try {
            Vibrator v = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) v.cancel();
        } catch (Exception ignored) {}
        try {
            c.stopService(new Intent().setClassName(c, C_ALARM_SERVICE));
        } catch (Exception ignored) {}
        Log.i(TAG, "killAlarm: vibrator cancelled, service stopped");
        cancelPendingKill();
        sKillRunnable = () -> {
            Log.w(TAG, "killAlarm: final safety net - killing process");
            android.os.Process.killProcess(android.os.Process.myPid());
        };
        sHandler.postDelayed(sKillRunnable, 2000);
    }

    /**
     * Replacement for {@code o2.b.e(Context, path, data, callback)} (the app's sendMessageToAll):
     * instead of sending it to the Wear nodes, it hands it to the bridge.
     */
    public static void send(Context c, String path, String data) {
        if ("/w_alarm/dismiss".equals(path) || "/w_alarm/snooze".equals(path)) {
            sShown.acted();
            hideEntry(c);
        }
        out(c, new Intent().putExtra(EXTRA_PATH, path)
                .putExtra(EXTRA_DATA, data)
                .putExtra(EXTRA_ALERT, sShown.alert()));
    }

    private static void outFailed(Context c, long alert, long start) {
        out(c, new Intent().putExtra(EXTRA_PATH, PATH_FAILED)
                .putExtra(EXTRA_ALERT, alert).putExtra(EXTRA_START, start));
    }

    private static void out(Context c, Intent i) {
        Log.i(TAG, "out " + i.getStringExtra(EXTRA_PATH) + " " + i.getStringExtra(EXTRA_DATA));
        c.sendBroadcast(i.setAction(ACTION_OUT).setPackage(BRIDGE_PKG), PERM);
    }
}
