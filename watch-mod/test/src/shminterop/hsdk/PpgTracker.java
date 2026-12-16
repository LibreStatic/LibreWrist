package shminterop.hsdk;

import android.content.Context;

/**
 * Host-test shadow of the real PpgTracker (run-tests.sh only, never dexed): the real one binds
 * the Health Tracking service over Android binder types (Parcel, IBinder, Looper) the host can
 * neither compile nor run. Only the surface BpAdapter uses is declared; the tests drive
 * BpAdapter's own listener directly, so no behaviour lives here. If BpAdapter starts calling
 * more of the real tracker, this class fails to compile until it is extended.
 */
public class PpgTracker {
    public interface Listener {
        /** Registered with the service; data (or an error) follows. */
        void onArmed();
        void onBatch(PpgBatch batch);
        void onError(HealthError error);
        /** The watch does not offer PPG through the service. */
        void onUnsupported();
        void onConnectionFailed(String reason);
        void onConnectionEnded();
    }

    /** Every tracker the code under test created, oldest first (tests read it). */
    public static final java.util.List<PpgTracker> instances =
            new java.util.concurrent.CopyOnWriteArrayList<PpgTracker>();

    public volatile boolean started, stopped;

    public PpgTracker(Context context, Listener listener) {
        instances.add(this);
    }

    public PpgTracker(Context context, java.util.List<String> channels, Listener listener) {
        instances.add(this);
    }

    /** Test hook: what {@link #trackerType()} answers, and the preferred types of the last instance. */
    public static volatile String armedType;
    public static volatile java.util.List<String> lastPreferred;
    public static volatile int starts;

    public PpgTracker(Context context, java.util.List<String> channels,
                      java.util.List<String> preferredTypes, Listener listener) {
        lastPreferred = preferredTypes;
        instances.add(this);
    }

    /** Test hook: whether the last instance was allowed into the wire dump. */
    public static volatile boolean lastWireDump;

    public void setWireDump(boolean on) {
        lastWireDump = on;
    }

    public String trackerType() {
        return armedType;
    }

    public void start() {
        starts++;
        started = true;
    }

    public void stop() {
        stopped = true;
    }
}
