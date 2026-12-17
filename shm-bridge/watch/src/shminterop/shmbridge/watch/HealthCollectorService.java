package shminterop.shmbridge.watch;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * Watch-side health collection for the local Health+ sync (contract: docs/shealth-local-sync.md).
 * Foreground service of type {@code health}, running only while the phone has enabled the
 * {@code health} capability ({@link BridgeHub}'s {@code health/config}).
 *
 * <p>Sensors feed the pure-Java {@link EpochAggregator}. ACTIVE: step counter (5 min report
 * latency), heart rate in a 60 s window every 10 min. REST (no steps for 20 min on the wrist, see
 * {@link RestModeTracker}): heart rate continuous (30 s latency) plus accelerometer, flushed on
 * every heart-rate batch. A tick every 5 min seals epochs and feeds the mode decision; every 15
 * min (and on a mode change) the sealed epochs go to the {@link HealthOutbox} and are sent to the
 * phone. Sealed epochs are held in memory between outbox writes, so a killed process loses up to
 * 15 min of already sealed data.</p>
 *
 * <p>Privacy: logs carry counts and sequence numbers only, never values. A missing sensor or
 * permission is logged once and skipped; nothing here throws out of a callback.</p>
 */
public class HealthCollectorService extends Service {

    static final String TAG = BridgeHub.TAG;
    static final String CH = "health";
    static final int NOTIF_ID = 2;
    static final String ACTION_TICK = "shminterop.shmbridge.health.TICK";
    static final String ACTION_HR_START = "shminterop.shmbridge.health.HR_START";
    static final String ACTION_HR_STOP = "shminterop.shmbridge.health.HR_STOP";

    static final long TICK_MS = 5 * 60 * 1000L;
    static final long OUTBOX_EVERY_MS = 15 * 60 * 1000L;
    static final long STORE_EVERY_MS = 5 * 60 * 1000L;
    static final long HR_WINDOW_EVERY_MS = 10 * 60 * 1000L;
    static final long HR_WINDOW_MS = 60 * 1000L;
    static final long STEP_LATENCY_ACTIVE_US = 5 * 60 * 1000000L;
    static final long REST_LATENCY_US = 30 * 1000000L;
    static final int ACCEL_PERIOD_US = 160000;
    static final long WAKELOCK_MS = 10000;
    static final long MIN_REST_TICK_MS = 30000;
    static final long FLUSH_GRACE_MS = 3000;

    // Debug view (BridgeActionReceiver DEBUG_HEALTH); written on the handler thread.
    private static volatile boolean running;
    private static volatile HealthCollectorService active;
    private static volatile String modeName = "off";
    private static volatile long lastSealAt;
    private static volatile int lastSealEpochs;
    private static volatile int heldEpochs;

    private HandlerThread thread;
    private Handler handler;
    private SensorManager sm;
    private AlarmManager am;
    private PowerManager.WakeLock wl;
    private final EpochAggregator agg = new EpochAggregator();
    private final RestModeTracker tracker = new RestModeTracker();
    private final List<EpochAggregator.Epoch> held = new ArrayList<>();
    private long lastOutboxAt;
    private long lastStoreAt;
    private long lastTickAt;
    private long lastAccelFlushAt;
    private boolean hrWindowOpen;
    private final java.util.Set<String> warned = new java.util.HashSet<>();

    private Sensor stepSensor, hrSensor, offbodySensor, accelSensor;

    // ------------------------------------------------------------------ static helpers

    static HealthOutbox outbox(Context c) {
        return BridgeHub.get(c).healthOutbox();
    }

    /** Starts the service when the phone enabled health; failures are logged, never thrown. */
    static void startIfEnabled(Context c) {
        if (BridgeHub.healthEnabled(c)) start(c);
    }

    static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, HealthCollectorService.class));
        } catch (Exception e) {
            Log.w(TAG, "health: collector not started: " + e.getClass().getSimpleName());
        }
    }

    static void stop(Context c) {
        try {
            c.stopService(new Intent(c, HealthCollectorService.class));
        } catch (Exception e) {
            Log.w(TAG, "health: collector not stopped: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Debug (BridgeActionReceiver {@code DEBUG_HEALTH_SIM}, shell only): feeds simulated sensor
     * readings into the running collector on its handler thread, timestamped now. Only the fields
     * that are not null are applied; logs which, never their values.
     */
    static void debugSim(final Long steps, final Integer wrist, final Integer hr) {
        final HealthCollectorService s = active;
        if (s == null || !running || s.handler == null) {
            Log.i(TAG, "health sim: collector not running");
            return;
        }
        if (wrist != null && wrist != 0 && wrist != 1) {
            Log.w(TAG, "health sim: wrist must be 0 or 1");
            return;
        }
        final long now = SystemClock.elapsedRealtimeNanos();
        s.handler.post(new Runnable() {
            @Override public void run() {
                if (!running || active != s) return;
                if (steps != null) s.onStepCounter(steps, now);
                if (wrist != null) s.onOffBody(wrist == 1, now);
                if (hr != null) s.onHeartRate(hr, true, now);
                Log.i(TAG, "health sim: applied steps=" + (steps != null ? 1 : 0)
                        + " wrist=" + (wrist != null ? 1 : 0) + " hr=" + (hr != null ? 1 : 0));
            }
        });
    }

    /**
     * Debug (BridgeActionReceiver {@code DEBUG_HEALTH --ez now true}, shell only): seals what can
     * be sealed now, writes the outbox and sends pending immediately instead of waiting for the
     * 5/15-minute ticks.
     */
    static void debugNow() {
        final HealthCollectorService s = active;
        if (s == null || !running || s.handler == null) {
            Log.i(TAG, "health flush: collector not running");
            return;
        }
        s.handler.post(new Runnable() {
            @Override public void run() {
                if (!running || active != s) return;
                s.tick(true);
            }
        });
    }

    /** One-line state for the debug hook. */
    static String dump(Context c) {
        int pending = 0;
        try { pending = outbox(c).pending().size(); } catch (Throwable ignored) {}
        return "health: enabled=" + BridgeHub.healthEnabled(c) + " running=" + running + " mode=" + modeName
                + " pendingBatches=" + pending + " heldEpochs=" + heldEpochs
                + " lastSealAgoS=" + (lastSealAt == 0 ? -1 : (System.currentTimeMillis() - lastSealAt) / 1000)
                + " lastSealEpochs=" + lastSealEpochs;
    }

    // ------------------------------------------------------------------ lifecycle

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        sm = (SensorManager) getSystemService(SENSOR_SERVICE);
        am = (AlarmManager) getSystemService(ALARM_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shminterop:health");
        wl.setReferenceCounted(false);
        thread = new HandlerThread("health-sensors");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!BridgeHub.healthEnabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startAsForeground();
        } catch (Throwable t) {
            Log.w(TAG, "health: foreground refused: " + t.getClass().getSimpleName());
            stopSelf();
            return START_NOT_STICKY;
        }
        final String action = intent == null ? null : intent.getAction();
        handler.post(new Runnable() {
            @Override public void run() {
                try {
                    if (!running) init();
                    else if (ACTION_TICK.equals(action)) tick(false);
                    else if (ACTION_HR_START.equals(action)) hrWindowStart();
                    else if (ACTION_HR_STOP.equals(action)) hrWindowStop();
                } catch (Throwable t) {
                    Log.w(TAG, "health: " + action + " failed: " + t);
                }
            }
        });
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        final Handler h = handler;
        final HandlerThread t = thread;
        if (h != null) {
            // Stop on the handler thread so it cannot race with a running tick.
            h.post(new Runnable() {
                @Override public void run() {
                    try { shutdown(); } catch (Throwable e) { Log.w(TAG, "health: shutdown: " + e); }
                    if (t != null) t.quitSafely();
                }
            });
        }
        running = false;
        if (active == this) active = null;
        modeName = "off";
        super.onDestroy();
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CH, CallMirror.str(this, "health_channel"),
                NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("SHM Bridge")
                .setContentText(CallMirror.str(this, "health_text"))
                .setOngoing(true)
                .build();
        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH);
    }

    // ------------------------------------------------------------------ handler thread: setup / teardown

    private void init() {
        running = true;
        active = this;
        agg.restoreState(prefs().getString("agg", null));
        stepSensor = sensor(Sensor.TYPE_STEP_COUNTER, false, "step counter");
        offbodySensor = sensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT, true, "offbody detector");
        hrSensor = sensor(Sensor.TYPE_HEART_RATE, true, "heart rate");
        accelSensor = sensor(Sensor.TYPE_ACCELEROMETER, false, "accelerometer");
        long now = System.currentTimeMillis();
        lastTickAt = now;
        lastOutboxAt = now;
        register(offbodySensor, SensorManager.SENSOR_DELAY_NORMAL, 0, "offbody detector");
        try { outbox(this).prune(now); } catch (Throwable t) { Log.w(TAG, "health: prune: " + t); }
        enterMode(RestModeTracker.Mode.ACTIVE);
        scheduleTick();
        // Anything left in the outbox from before a restart goes out as soon as the link allows.
        BridgeHub.get(this).sendPendingHealth();
        Log.i(TAG, "health: collector started");
    }

    private void shutdown() {
        sm.unregisterListener(listener);
        cancelAlarm(ACTION_TICK);
        cancelAlarm(ACTION_HR_START);
        cancelAlarm(ACTION_HR_STOP);
        long now = System.currentTimeMillis();
        agg.setAccelerometer(now, false);
        if (wl.isHeld()) wl.release();
        // Seal what is sealable and keep it: the next start sends it.
        try {
            held.addAll(agg.seal(now));
            storeHeld(true);
        } catch (Throwable t) {
            Log.w(TAG, "health: final store: " + t);
        }
        Log.i(TAG, "health: collector stopped");
        if (active == this) active = null;
    }

    private SharedPreferences prefs() { return getSharedPreferences("bridge_health", MODE_PRIVATE); }

    // ------------------------------------------------------------------ modes

    private void enterMode(RestModeTracker.Mode mode) {
        long now = System.currentTimeMillis();
        modeName = mode.name();
        unregister(stepSensor);
        unregister(accelSensor);
        unregister(hrSensor);
        hrWindowOpen = false;
        cancelAlarm(ACTION_HR_START);
        cancelAlarm(ACTION_HR_STOP);
        agg.setAccelerometer(now, false);
        if (mode == RestModeTracker.Mode.REST) {
            register(stepSensor, SensorManager.SENSOR_DELAY_NORMAL, REST_LATENCY_US, "step counter");
            if (register(accelSensor, ACCEL_PERIOD_US, REST_LATENCY_US, "accelerometer")) {
                agg.setAccelerometer(now, true);
            }
            if (register(hrSensor, SensorManager.SENSOR_DELAY_NORMAL, REST_LATENCY_US, "heart rate")) {
                hrWindowOpen = true;
            }
        } else {
            register(stepSensor, SensorManager.SENSOR_DELAY_NORMAL, STEP_LATENCY_ACTIVE_US, "step counter");
            hrWindowStart();
        }
        Log.i(TAG, "health: mode " + mode);
    }

    private void hrWindowStart() {
        if (tracker.mode() != RestModeTracker.Mode.ACTIVE || hrSensor == null) return;
        if (!hrWindowOpen && register(hrSensor, SensorManager.SENSOR_DELAY_NORMAL, 0, "heart rate")) {
            hrWindowOpen = true;
        }
        setAlarm(ACTION_HR_STOP, System.currentTimeMillis() + HR_WINDOW_MS, true);
        setAlarm(ACTION_HR_START, System.currentTimeMillis() + HR_WINDOW_EVERY_MS, true);
    }

    private void hrWindowStop() {
        if (tracker.mode() != RestModeTracker.Mode.ACTIVE || hrSensor == null) return;
        try { sm.flush(listener); } catch (Throwable ignored) {}
        hrWindowOpen = false;
        // The flushed samples are delivered asynchronously: keep the sensor registered briefly.
        wl.acquire(WAKELOCK_MS);
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (!hrWindowOpen) unregister(hrSensor);
                if (wl.isHeld()) wl.release();
            }
        }, FLUSH_GRACE_MS);
    }

    private void unregister(Sensor s) {
        if (s == null) return;
        try { sm.unregisterListener(listener, s); } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------ sealing / sending

    /** Seals, feeds the mode decision and (every 15 min, or when forced) hands epochs to the outbox. */
    private void tick(boolean forceStore) {
        long now = System.currentTimeMillis();
        lastTickAt = now;
        wl.acquire(WAKELOCK_MS);
        try {
            List<EpochAggregator.Epoch> sealed = agg.seal(now);
            lastSealAt = now;
            lastSealEpochs = sealed.size();
            RestModeTracker.Mode before = tracker.mode();
            for (EpochAggregator.Epoch e : sealed) tracker.observe(e.m, e.s, e.w);
            RestModeTracker.Mode after = tracker.advance(agg.sealedUpTo());
            held.addAll(sealed);
            heldEpochs = held.size();
            boolean changed = after != before;
            // Written to the outbox every STORE_EVERY_MS (REST ticks every 30 s would make tiny
            // batches); sending, which wakes the phone, waits for the batch period. The aggregator
            // state (step baseline, sealed boundary) is saved only when nothing sealed is left in
            // memory: after a restart the steps of the unsaved minutes are still counted (from the
            // older baseline) instead of being skipped; their heart rate is lost.
            boolean send = forceStore || changed || now - lastOutboxAt >= OUTBOX_EVERY_MS;
            if (send || now - lastStoreAt >= STORE_EVERY_MS) storeHeld(send);
            if (held.isEmpty()) prefs().edit().putString("agg", agg.saveState()).apply();
            Log.i(TAG, "health: tick sealed=" + sealed.size() + " held=" + held.size() + " mode=" + after);
            if (changed) enterMode(after);
        } catch (Throwable t) {
            Log.w(TAG, "health: tick failed: " + t);
        } finally {
            if (wl.isHeld()) wl.release();
        }
        scheduleTick();
    }

    private void storeHeld(boolean send) {
        lastStoreAt = System.currentTimeMillis();
        if (send) lastOutboxAt = lastStoreAt;
        if (held.isEmpty()) {
            if (send) BridgeHub.get(this).sendPendingHealth();
            return;
        }
        try {
            List<HealthOutbox.Batch> made = outbox(this).append(held);
            Log.i(TAG, "health: outbox +" + made.size() + " batches, " + held.size() + " epochs");
            held.clear();
            heldEpochs = 0;
            outbox(this).prune(System.currentTimeMillis());
            if (send) BridgeHub.get(this).sendPendingHealth();
        } catch (Throwable t) {
            // Keep the epochs in memory and retry on the next store.
            Log.w(TAG, "health: outbox write failed: " + t);
        }
    }

    // ------------------------------------------------------------------ sensors

    // -------------------------------------------------- sensor inputs (also fed by DEBUG_HEALTH_SIM)

    /** A cumulative step counter reading; {@code elapsedNanos} is elapsedRealtimeNanos. */
    void onStepCounter(long value, long elapsedNanos) {
        agg.onStepCounter(wall(elapsedNanos), value);
    }

    /** A heart-rate batch sample; unreliable/no-contact samples are dropped by the aggregator. */
    void onHeartRate(int bpm, boolean reliable, long elapsedNanos) {
        agg.onHeartRate(wall(elapsedNanos), bpm, reliable);
        onHrBatchEvent();
    }

    /** An off-body detector change ({@code onWrist} true = 1.0 on wrist). */
    void onOffBody(boolean onWrist, long elapsedNanos) {
        long ts = wall(elapsedNanos);
        agg.onWear(ts, onWrist);
        RestModeTracker.Mode before = tracker.mode();
        RestModeTracker.Mode after = tracker.onWear(Math.floorDiv(ts, EpochAggregator.MINUTE_MS), onWrist);
        Log.i(TAG, "health: wear " + (onWrist ? "on" : "off"));
        if (after != before) enterMode(after);
    }

    private final SensorEventListener listener = new SensorEventListener() {
        @Override public void onSensorChanged(SensorEvent e) {
            try {
                long ts = wall(e.timestamp);
                switch (e.sensor.getType()) {
                    case Sensor.TYPE_STEP_COUNTER:
                        onStepCounter((long) e.values[0], e.timestamp);
                        break;
                    case Sensor.TYPE_HEART_RATE:
                        // SENSOR_STATUS_NO_CONTACT (-1) and UNRELIABLE (0) are dropped.
                        onHeartRate(Math.round(e.values[0]),
                                e.accuracy > SensorManager.SENSOR_STATUS_UNRELIABLE, e.timestamp);
                        break;
                    case Sensor.TYPE_ACCELEROMETER:
                        agg.onAccel(ts, e.values[0], e.values[1], e.values[2]);
                        break;
                    case Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT:
                        onOffBody(e.values[0] >= 0.5f, e.timestamp);
                        break;
                    default:
                }
            } catch (Throwable t) {
                Log.w(TAG, "health: sensor event: " + t);
            }
        }

        @Override public void onAccuracyChanged(Sensor s, int accuracy) {}
    };

    /** Heart-rate events arrive in batches: flush the accelerometer (REST) and check the mode, throttled. */
    private void onHrBatchEvent() {
        if (tracker.mode() != RestModeTracker.Mode.REST) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastAccelFlushAt < MIN_REST_TICK_MS - 5000) return;
        lastAccelFlushAt = now;
        if (accelSensor != null) { try { sm.flush(listener); } catch (Throwable ignored) {} }
        if (System.currentTimeMillis() - lastTickAt >= MIN_REST_TICK_MS) {
            handler.post(new Runnable() { @Override public void run() { tick(false); } });
        }
    }

    private static long wall(long sensorNanos) {
        return System.currentTimeMillis() - SystemClock.elapsedRealtime() + sensorNanos / 1000000L;
    }

    private Sensor sensor(int type, boolean wakeUp, String name) {
        try {
            Sensor s = sm.getDefaultSensor(type, wakeUp);
            if (s == null) warnOnce(name, "health: no " + name + " sensor on this watch");
            return s;
        } catch (Throwable t) {
            warnOnce(name, "health: " + name + " lookup failed: " + t.getClass().getSimpleName());
            return null;
        }
    }

    private boolean register(Sensor s, int periodUs, long latencyUs, String name) {
        if (s == null) return false;
        try {
            boolean ok = sm.registerListener(listener, s, periodUs, (int) Math.min(Integer.MAX_VALUE, latencyUs), handler);
            if (!ok) warnOnce(name, "health: " + name + " registration refused");
            return ok;
        } catch (Throwable t) {
            warnOnce(name, "health: " + name + " registration failed: " + t.getClass().getSimpleName());
            return false;
        }
    }

    private void warnOnce(String key, String msg) {
        if (warned.add(key)) Log.w(TAG, msg);
    }

    // ------------------------------------------------------------------ alarms

    private PendingIntent pi(String action) {
        Intent i = new Intent(this, HealthCollectorService.class).setAction(action);
        return PendingIntent.getForegroundService(this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void setAlarm(String action, long atWallMs, boolean exact) {
        try {
            if (exact && am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atWallMs, pi(action));
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atWallMs, pi(action));
            }
        } catch (Throwable t) {
            warnOnce("alarm", "health: alarm not set: " + t.getClass().getSimpleName());
        }
    }

    private void cancelAlarm(String action) {
        try { am.cancel(pi(action)); } catch (Throwable ignored) {}
    }

    private void scheduleTick() {
        setAlarm(ACTION_TICK, System.currentTimeMillis() + TICK_MS, false);
    }
}
