package shminterop.shmbridge.watch;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.health.services.client.ExerciseClient;
import androidx.health.services.client.ExerciseUpdateCallback;
import androidx.health.services.client.data.Availability;
import androidx.health.services.client.data.CumulativeDataPoint;
import androidx.health.services.client.data.DataPointContainer;
import androidx.health.services.client.data.DataType;
import androidx.health.services.client.data.ExerciseCapabilities;
import androidx.health.services.client.data.ExerciseConfig;
import androidx.health.services.client.data.ExerciseEvent;
import androidx.health.services.client.data.ExerciseEndReason;
import androidx.health.services.client.data.ExerciseInfo;
import androidx.health.services.client.data.ExerciseLapSummary;
import androidx.health.services.client.data.ExerciseState;
import androidx.health.services.client.data.ExerciseTrackedStatus;
import androidx.health.services.client.data.ExerciseType;
import androidx.health.services.client.data.ExerciseTypeCapabilities;
import androidx.health.services.client.data.ExerciseUpdate;
import androidx.health.services.client.data.HeartRateAccuracy;
import androidx.health.services.client.data.LocationAccuracy;
import androidx.health.services.client.data.LocationData;
import androidx.health.services.client.data.SampleDataPoint;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;

/**
 * Workout recorder (docs/workouts.md): records one exercise through Health Services'
 * {@link ExerciseClient} and writes it to {@code files/workouts/<uuid>.json} ({@link WorkoutStore}).
 * Foreground service of types {@code health|location}. No UI and no phone link yet.
 *
 * <p>Start: {@link #ACTION_START} with the extra {@link #EXTRA_SPORT} ({@code running}, {@code walking},
 * {@code cycling}). Stop: {@link #ACTION_STOP}. The service is not exported; the shell reaches it through
 * {@link WorkoutActionReceiver}, which is guarded with {@code android.permission.DUMP} like
 * {@link BridgeActionReceiver}.</p>
 *
 * <p>Only the data types the watch supports for the sport, and for which the permission is granted, are
 * requested; what was left out is recorded in the session's {@code flags}. A running exercise owned by this
 * app (the process died and the service restarted) is resumed, not restarted; an exercise owned by another
 * app is never touched and the start is refused. Everything runs on one handler thread: Health Services
 * delivers its updates and future results there.</p>
 *
 * <p>Privacy: logs carry states and sample counts only, never heart rate, position, distance or energy.</p>
 */
public class WorkoutService extends Service {

    static final String TAG = BridgeHub.TAG;
    static final String CH = "workout";
    static final int NOTIF_ID = 3;
    public static final String ACTION_START = "shminterop.shmbridge.watch.action.WORKOUT_START";
    public static final String ACTION_STOP = "shminterop.shmbridge.watch.action.WORKOUT_STOP";
    public static final String EXTRA_SPORT = "sport";

    static final long CHECKPOINT_EVERY_MS = 60 * 1000L;
    static final long WAKELOCK_MS = 10000;
    /** How long to wait for the final ENDED update after endExerciseAsync before closing the file anyway. */
    static final long END_WAIT_MS = 15000;

    private enum Phase { IDLE, STARTING, ACTIVE, DONE }

    // Debug view (dump); written on the handler thread.
    private static volatile String phaseName = "off";

    private HandlerThread thread;
    private Handler handler;
    private Executor executor;
    private PowerManager.WakeLock wl;
    private WorkoutStore store;

    // Handler thread only.
    private Phase phase = Phase.IDLE;
    private ExerciseClient client;
    private WorkoutSession session;
    private boolean stopRequested;
    private boolean ending;
    private long lastSaveAt;
    private final Callback callback = new Callback();
    private boolean callbackSet;

    // ------------------------------------------------------------------ static helpers

    /** Starts a workout; {@code sport} is running, walking or cycling. Failures are logged, never thrown. */
    static void start(Context c, String sport) {
        try {
            c.startForegroundService(new Intent(c, WorkoutService.class)
                    .setAction(ACTION_START).putExtra(EXTRA_SPORT, sport));
        } catch (Exception e) {
            Log.w(TAG, "workout: not started: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Stops the workout. Goes through startForegroundService on purpose: after a process restart the
     * service re-attaches to an exercise that is still running so that it can end it.
     */
    static void stop(Context c) {
        try {
            c.startForegroundService(new Intent(c, WorkoutService.class).setAction(ACTION_STOP));
        } catch (Exception e) {
            Log.w(TAG, "workout: stop not delivered: " + e.getClass().getSimpleName());
        }
    }

    static String dump() { return "workout: phase=" + phaseName; }

    /** Sport name to Health Services type, or null. */
    static ExerciseType typeOf(String sport) {
        if ("running".equals(sport)) return ExerciseType.RUNNING;
        if ("walking".equals(sport)) return ExerciseType.WALKING;
        if ("cycling".equals(sport)) return ExerciseType.BIKING;
        return null;
    }

    static String sportOf(ExerciseType t) {
        if (t.equals(ExerciseType.RUNNING)) return "running";
        if (t.equals(ExerciseType.WALKING)) return "walking";
        if (t.equals(ExerciseType.BIKING)) return "cycling";
        return "other";
    }

    // ------------------------------------------------------------------ lifecycle

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shminterop:workout");
        wl.setReferenceCounted(false);
        store = new WorkoutStore(new File(getFilesDir(), "workouts"));
        thread = new HandlerThread("workout");
        thread.start();
        handler = new Handler(thread.getLooper());
        executor = new Executor() {
            @Override public void execute(Runnable r) { handler.post(r); }
        };
    }

    @Override
    public int onStartCommand(Intent intent, int flags, final int startId) {
        // A service started with startForegroundService must call startForeground quickly, whatever follows.
        if (!startAsForeground()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        final String action = intent == null ? null : intent.getAction();
        final String sport = intent == null ? null : intent.getStringExtra(EXTRA_SPORT);
        handler.post(new Runnable() {
            @Override public void run() {
                try {
                    handleCommand(action, sport);
                } catch (Throwable t) {
                    Log.w(TAG, "workout: " + action + " failed: " + t.getClass().getSimpleName());
                    abort();
                }
            }
        });
        // A restart after the process was killed arrives with a null intent: resume what is running.
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        final Handler h = handler;
        final HandlerThread t = thread;
        if (h != null) {
            h.post(new Runnable() {
                @Override public void run() {
                    try { shutdown(); } catch (Throwable e) { Log.w(TAG, "workout: shutdown failed"); }
                    if (t != null) t.quitSafely();
                }
            });
        }
        phaseName = "off";
        super.onDestroy();
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean startAsForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CH, CallMirror.str(this, "workout_channel"),
                    NotificationManager.IMPORTANCE_LOW));
            Notification n = new Notification.Builder(this, CH)
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle("SHM Bridge")
                    .setContentText(CallMirror.str(this, "workout_text"))
                    .setOngoing(true)
                    .build();
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH;
            // The location type needs a location grant at this moment; without it the workout runs without GPS.
            if (granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            try {
                startForeground(NOTIF_ID, n, type);
            } catch (SecurityException e) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "workout: foreground refused: " + t.getClass().getSimpleName());
            return false;
        }
    }

    // ------------------------------------------------------------------ handler thread: commands

    private void handleCommand(String action, String sport) {
        if (ACTION_STOP.equals(action)) {
            stopRequested = true;
            if (phase == Phase.ACTIVE) endExercise();
            else if (phase == Phase.IDLE) begin(null, true); // re-attach after a restart, to end it
            return; // STARTING: handled when the start completes
        }
        if (phase != Phase.IDLE) {
            Log.i(TAG, "workout: start ignored, phase=" + phase);
            return;
        }
        if (ACTION_START.equals(action)) {
            if (typeOf(sport) == null) {
                Log.w(TAG, "workout: unknown sport");
                abort();
                return;
            }
            begin(sport, false);
        } else {
            begin(null, true); // null intent (service restart) or unknown action: resume only
        }
    }

    private void setPhase(Phase p) {
        phase = p;
        phaseName = p.name().toLowerCase();
    }

    /** Looks at the exercise Health Services tracks for this app, then resumes it or starts a new one. */
    private void begin(final String sport, final boolean resumeOnly) {
        setPhase(Phase.STARTING);
        client = WorkoutSupport.client(this).getExerciseClient();
        await(client.getCurrentExerciseInfoAsync(), new Done<ExerciseInfo>() {
            @Override public void done(ExerciseInfo info, Throwable err) {
                if (err != null || info == null) {
                    Log.w(TAG, "workout: exercise info failed: " + name(err));
                    abort();
                    return;
                }
                int status = info.getExerciseTrackedStatus();
                long now = System.currentTimeMillis();
                if (status == ExerciseTrackedStatus.OTHER_APP_IN_PROGRESS) {
                    Log.w(TAG, "workout: another app owns an active exercise, not starting");
                    store.finishLeftovers(null, now);
                    abort();
                } else if (status == ExerciseTrackedStatus.OWNED_EXERCISE_IN_PROGRESS) {
                    resume();
                } else if (status == ExerciseTrackedStatus.NO_EXERCISE_IN_PROGRESS) {
                    // Whatever is left in progress on disk belongs to an exercise that is gone.
                    int n = store.finishLeftovers(null, now);
                    if (n > 0) Log.i(TAG, "workout: closed " + n + " leftover session(s)");
                    if (resumeOnly) abort(); else startNew(sport);
                } else {
                    Log.w(TAG, "workout: unknown tracked status, leaving things as they are");
                    abort();
                }
            }
        });
    }

    /** An exercise of ours is running: attach to it and keep the matching file. */
    private void resume() {
        java.util.List<WorkoutSession> open = store.inProgress();
        WorkoutSession keep = open.isEmpty() ? null : open.get(open.size() - 1);
        store.finishLeftovers(keep == null ? null : keep.id, System.currentTimeMillis());
        session = keep; // null: created from the first update
        Log.i(TAG, "workout: resuming the running exercise, checkpoint=" + (keep != null));
        setPhase(Phase.ACTIVE);
        registerCallback();
        if (stopRequested) endExercise();
    }

    private void startNew(String sport) {
        final ExerciseType type = typeOf(sport);
        final String sportName = sport;
        await(client.getCapabilitiesAsync(), new Done<ExerciseCapabilities>() {
            @Override public void done(ExerciseCapabilities caps, Throwable err) {
                if (err != null || caps == null) {
                    Log.w(TAG, "workout: capabilities failed: " + name(err));
                    abort();
                    return;
                }
                if (!caps.getSupportedExerciseTypes().contains(type)) {
                    Log.w(TAG, "workout: sport not supported by this watch: " + sportName);
                    abort();
                    return;
                }
                if (!granted(Manifest.permission.ACTIVITY_RECOGNITION)) {
                    Log.w(TAG, "workout: ACTIVITY_RECOGNITION not granted, not starting");
                    abort();
                    return;
                }
                launch(type, sportName, caps.getExerciseTypeCapabilities(type));
            }
        });
    }

    private void launch(ExerciseType type, String sport, ExerciseTypeCapabilities tc) {
        WorkoutSession s = new WorkoutSession(WorkoutStore.newId(), sport, System.currentTimeMillis());
        Set<DataType<?, ?>> supported = tc.getSupportedDataTypes();
        Set<DataType<?, ?>> want = new HashSet<>();

        boolean hrOk = granted(Manifest.permission.BODY_SENSORS)
                || granted("android.permission.health.READ_HEART_RATE");
        if (!hrOk) s.note("heart_rate_permission_missing");
        else add(want, supported, DataType.HEART_RATE_BPM, s);

        boolean locOk = granted(Manifest.permission.ACCESS_FINE_LOCATION);
        boolean gps = false;
        if (!locOk) s.note("location_permission_missing");
        else if (!supported.contains(DataType.LOCATION)) s.note("gps_unsupported");
        else {
            gps = true;
            want.add(DataType.LOCATION);
        }
        s.gps = gps;

        add(want, supported, DataType.DISTANCE_TOTAL, s);
        add(want, supported, DataType.CALORIES_TOTAL, s);
        add(want, supported, DataType.SPEED, s);
        add(want, supported, DataType.ELEVATION_GAIN_TOTAL, s);
        add(want, supported, DataType.ELEVATION_LOSS_TOTAL, s);
        add(want, supported, DataType.ABSOLUTE_ELEVATION, s);
        if (type.equals(ExerciseType.RUNNING) || type.equals(ExerciseType.WALKING)) {
            add(want, supported, DataType.STEPS_TOTAL, s);
        }

        ExerciseConfig cfg = ExerciseConfig.builder(type)
                .setDataTypes(want)
                .setIsGpsEnabled(gps)
                .setIsAutoPauseAndResumeEnabled(false)
                .build();
        session = s;
        registerCallback();
        Log.i(TAG, "workout: starting " + sport + " dataTypes=" + want.size() + " gps=" + gps
                + " flags=" + s.flags);
        await(client.startExerciseAsync(cfg), new Done<Void>() {
            @Override public void done(Void v, Throwable err) {
                if (err != null) {
                    Log.w(TAG, "workout: start failed: " + name(err));
                    session = null;
                    abort();
                    return;
                }
                setPhase(Phase.ACTIVE);
                save(true);
                if (stopRequested) endExercise();
            }
        });
    }

    private static void add(Set<DataType<?, ?>> want, Set<DataType<?, ?>> supported, DataType<?, ?> t,
                            WorkoutSession s) {
        if (supported.contains(t)) want.add(t);
        else s.note("unsupported:" + t.getName());
    }

    private void registerCallback() {
        if (callbackSet) return;
        callbackSet = true;
        client.setUpdateCallback(executor, callback);
    }

    private void endExercise() {
        if (ending) return;
        ending = true;
        await(client.endExerciseAsync(), new Done<Void>() {
            @Override public void done(Void v, Throwable err) {
                if (err != null) {
                    // Most likely no exercise is running any more: close the file with what we have.
                    Log.w(TAG, "workout: end failed: " + name(err));
                    finishSession(System.currentTimeMillis(), WorkoutSession.END_USER);
                }
            }
        });
        // The final ENDED update normally closes the session; this covers one that never arrives.
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (phase != Phase.DONE) {
                    Log.w(TAG, "workout: no final update, closing");
                    finishSession(System.currentTimeMillis(), WorkoutSession.END_USER);
                }
            }
        }, END_WAIT_MS);
    }

    // ------------------------------------------------------------------ updates

    private final class Callback implements ExerciseUpdateCallback {
        @Override public void onRegistered() { Log.i(TAG, "workout: update callback registered"); }

        @Override public void onRegistrationFailed(Throwable throwable) {
            Log.w(TAG, "workout: callback registration failed: " + name(throwable));
            callbackSet = false;
            if (phase != Phase.DONE) finishSession(System.currentTimeMillis(), WorkoutSession.END_AUTO);
        }

        @Override public void onExerciseUpdateReceived(ExerciseUpdate update) {
            try {
                onUpdate(update);
            } catch (Throwable t) {
                Log.w(TAG, "workout: update failed: " + t.getClass().getSimpleName());
            }
        }

        @Override public void onLapSummaryReceived(ExerciseLapSummary lapSummary) { /* laps are not recorded */ }

        @Override public void onAvailabilityChanged(DataType<?, ?> dataType, Availability availability) {
            // Availability is a sensor state (acquiring, unavailable, off body), not a value.
            Log.i(TAG, "workout: availability " + dataType.getName() + " id=" + availability.getId());
        }

        @Override public void onExerciseEventReceived(ExerciseEvent event) { /* events are not recorded */ }
    }

    private void onUpdate(ExerciseUpdate u) {
        if (phase == Phase.DONE) return;
        wl.acquire(WAKELOCK_MS);
        long now = System.currentTimeMillis();
        // Boot instant: one reading of both clocks. Health Services stamps its data with the time since
        // boot (elapsed realtime), so wall clock = bootEpoch + durationFromBoot, the same as
        // DataPoint.getTimeInstant(bootInstant).
        long boot = WorkoutSession.bootEpochMs(now, SystemClock.elapsedRealtime());
        ExerciseState st = u.getExerciseStateInfo().getState();
        long updateAt = WorkoutSession.wallClockMs(boot, u.getUpdateDurationFromBoot().toMillis());

        if (session == null) { // resumed without a checkpoint file
            Instant started = u.getStartTime();
            ExerciseConfig cfg = u.getExerciseConfig();
            session = new WorkoutSession(WorkoutStore.newId(), sportOf(cfg.getExerciseType()),
                    started != null ? started.toEpochMilli() : now);
            session.gps = cfg.isGpsEnabled();
            session.note("resumed_without_checkpoint");
        }
        WorkoutSession s = session;

        boolean wasPaused = s.isPaused();
        if (!st.isEnded() && !st.isEnding()) {
            if (st.isPaused()) s.onPaused(updateAt); else s.onResumed(updateAt);
        }
        ExerciseUpdate.ActiveDurationCheckpoint cp = u.getActiveDurationCheckpoint();
        if (cp != null) s.setActiveCheckpoint(cp.getTime().toEpochMilli(), cp.getActiveDuration().toMillis());
        apply(s, u.getLatestMetrics(), boot);

        if (st.isEnded()) {
            int reason = u.getExerciseStateInfo().getEndReason();
            finishSession(updateAt, reason == ExerciseEndReason.USER_END
                    ? WorkoutSession.END_USER : WorkoutSession.END_AUTO);
            return;
        }
        save(wasPaused != s.isPaused());
    }

    private static long wall(long boot, Duration fromBoot) {
        return WorkoutSession.wallClockMs(boot, fromBoot.toMillis());
    }

    private static void apply(WorkoutSession s, DataPointContainer c, long boot) {
        for (SampleDataPoint<Double> p : c.getData(DataType.HEART_RATE_BPM)) {
            if (p.getAccuracy() instanceof HeartRateAccuracy
                    && ((HeartRateAccuracy) p.getAccuracy()).getSensorStatus()
                        == HeartRateAccuracy.SensorStatus.NO_CONTACT) continue;
            s.addHeartRate(wall(boot, p.getTimeDurationFromBoot()), p.getValue());
        }
        for (SampleDataPoint<LocationData> p : c.getData(DataType.LOCATION)) {
            LocationData l = p.getValue();
            double acc = p.getAccuracy() instanceof LocationAccuracy
                    ? ((LocationAccuracy) p.getAccuracy()).getHorizontalPositionErrorMeters() : Double.NaN;
            s.addLocation(wall(boot, p.getTimeDurationFromBoot()), l.getLatitude(), l.getLongitude(),
                    l.getAltitude(), acc);
        }
        for (SampleDataPoint<Double> p : c.getData(DataType.SPEED)) {
            s.addSpeed(wall(boot, p.getTimeDurationFromBoot()), p.getValue());
        }
        for (SampleDataPoint<Double> p : c.getData(DataType.ABSOLUTE_ELEVATION)) {
            s.addAltitude(p.getValue());
        }
        CumulativeDataPoint<Double> d = c.getData(DataType.DISTANCE_TOTAL);
        if (d != null) s.setDistanceM(d.getTotal());
        d = c.getData(DataType.CALORIES_TOTAL);
        if (d != null) s.setCaloriesKcal(d.getTotal());
        d = c.getData(DataType.ELEVATION_GAIN_TOTAL);
        if (d != null) s.setElevationGainM(d.getTotal());
        d = c.getData(DataType.ELEVATION_LOSS_TOTAL);
        if (d != null) s.setElevationLossM(d.getTotal());
        CumulativeDataPoint<Long> n = c.getData(DataType.STEPS_TOTAL);
        if (n != null) s.setSteps(n.getTotal());
    }

    // ------------------------------------------------------------------ files and teardown

    /** Writes a checkpoint when the last one is older than {@link #CHECKPOINT_EVERY_MS} (or {@code force}). */
    private void save(boolean force) {
        WorkoutSession s = session;
        if (s == null) return;
        long now = System.currentTimeMillis();
        if (!force && now - lastSaveAt < CHECKPOINT_EVERY_MS) return;
        try {
            store.save(s, now);
            lastSaveAt = now;
            Log.i(TAG, "workout: checkpoint hr=" + s.hr.size() + " loc=" + s.loc.size());
        } catch (IOException e) {
            Log.w(TAG, "workout: checkpoint failed: " + e.getClass().getSimpleName());
        }
    }

    /** Closes the file as finished, detaches from Health Services and stops the service. Runs once. */
    private void finishSession(long endMs, String reason) {
        if (phase == Phase.DONE) return;
        setPhase(Phase.DONE);
        WorkoutSession s = session;
        if (s != null) {
            s.finish(endMs, reason);
            try {
                store.save(s, System.currentTimeMillis());
                Log.i(TAG, "workout: finished reason=" + reason + " hr=" + s.hr.size() + " loc=" + s.loc.size());
            } catch (IOException e) {
                Log.w(TAG, "workout: final write failed: " + e.getClass().getSimpleName());
            }
        }
        detach();
        stopSelf();
    }

    /** Leaves without a session (nothing to write) and stops the service. */
    private void abort() {
        if (phase == Phase.DONE) return;
        setPhase(Phase.DONE);
        detach();
        stopSelf();
    }

    private void detach() {
        if (client != null && callbackSet) {
            callbackSet = false;
            try {
                client.clearUpdateCallbackAsync(callback);
            } catch (Throwable t) {
                Log.w(TAG, "workout: detach failed: " + t.getClass().getSimpleName());
            }
        }
    }

    /** Service destroyed (handler thread): keep the checkpoint of a session that is still running. */
    private void shutdown() {
        if (phase != Phase.DONE && session != null) save(true);
        if (wl.isHeld()) wl.release();
        Log.i(TAG, "workout: service stopped");
    }

    // ------------------------------------------------------------------ futures

    private interface Done<V> { void done(V value, Throwable error); }

    /** Calls {@code d} on the handler thread when {@code f} completes. */
    private <V> void await(final ListenableFuture<V> f, final Done<V> d) {
        f.addListener(new Runnable() {
            @Override public void run() {
                V v = null;
                Throwable err = null;
                try {
                    v = f.get();
                } catch (ExecutionException e) {
                    err = e.getCause() != null ? e.getCause() : e;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    err = e;
                } catch (Throwable t) {
                    err = t;
                }
                try {
                    d.done(v, err);
                } catch (Throwable t) {
                    Log.w(TAG, "workout: callback failed: " + t.getClass().getSimpleName());
                    abort();
                }
            }
        }, executor);
    }

    private static String name(Throwable t) { return t == null ? "none" : t.getClass().getSimpleName(); }
}
