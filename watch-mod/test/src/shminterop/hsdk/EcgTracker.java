package shminterop.hsdk;

import android.content.Context;

/**
 * Host-test shadow of the real EcgTracker (run-tests.sh only, never dexed): the real one binds the
 * Health Tracking service over Android binder types. Only the surface EcgAdapter uses is declared;
 * the tests drive EcgAdapter's own listener directly.
 */
public final class EcgTracker {
    public interface Listener {
        void onArmed();
        void onBatch(EcgBatch batch);
        void onError(HealthError error);
        void onUnsupported();
        void onConnectionFailed(String reason);
        void onConnectionEnded();
    }

    /** Test hook: runs inside {@link #stop}, like a batch that arrives while the service stops. */
    public Runnable duringStop;

    public EcgTracker(Context context, Listener listener) {}

    public void start() {}

    public void stop() {
        if (duringStop != null) duringStop.run();
    }
}
