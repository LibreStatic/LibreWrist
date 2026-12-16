package shminterop.hsdk;

import android.content.Context;
import android.os.RemoteException;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PPG tracker of the Health Tracking Service: connect, capability check, create, select the LED
 * channels, register the listener, deliver batches and errors; re-arms after a service restart.
 * The tracker type is the first of the preferred types that the service supports (PPG_ON_DEMAND
 * unless the caller names others); {@link #trackerType()} tells which one was armed.
 *
 * {@link Listener} callbacks may run on binder or main threads and must return quickly.
 */
public final class PpgTracker {
    private static final String TAG = "PpgTracker";
    /**
     * How long {@link #stop} waits for an arm already past its running check. An arm that takes
     * longer finishes the cleanup itself when its service call returns.
     */
    static final long ARM_WAIT_MS = 2000L;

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

    private final HealthClient client;
    private final Listener out;
    private final List<String> channels;
    private final List<String> preferredTypes;
    private volatile String type; // the armed tracker type; null until the capability check
    private final ListenerBinder binder;
    private volatile Thread workerThread;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "PpgTracker-arm");
            workerThread = t;
            return t;
        }
    });
    private volatile boolean running;
    /** Whether this tracker's data points may go to the armed wire dump (see PpgSink#wireDump). */
    private volatile boolean wireDump;
    /** True between a successful code 2 of this tracker and its code 3. */
    private volatile boolean registered;
    /** The tracker type whose key this tracker holds in {@link TrackerKeyGate#SHARED}; null when none. */
    private volatile String heldKey;
    private final AtomicBoolean finished = new AtomicBoolean();
    /** Guards {@link #armBusy} and the writes of {@link #running} that decide who cleans up. */
    private final Object armState = new Object();
    /** True while an arm runs past its running check; then the arm, not stop(), cleans up. */
    private boolean armBusy;
    private final TrackerKeyGate.Wanted stillRunning = new TrackerKeyGate.Wanted() {
        @Override public boolean stillWanted() { return running; }
    };

    /** Green-only tracker (BP). */
    public PpgTracker(Context context, Listener listener) {
        this(context, Collections.singletonList(ServiceProtocol.PPG_TYPE_GREEN), listener);
    }

    /** Tracker for the given LED channels (ServiceProtocol.PPG_TYPE_*), e.g. RED and IR for SpO2. */
    public PpgTracker(Context context, List<String> channels, Listener listener) {
        this(context, channels, Collections.singletonList(ServiceProtocol.TRACKER_PPG_ON_DEMAND), listener);
    }

    /**
     * Tracker for the given LED channels on the first supported type of {@code preferredTypes}
     * (ServiceProtocol.TRACKER_PPG_*), e.g. PPG_CONTINUOUS then PPG_ON_DEMAND.
     */
    public PpgTracker(Context context, List<String> channels, List<String> preferredTypes, Listener listener) {
        this.out = listener;
        this.channels = new ArrayList<String>(channels);
        this.preferredTypes = new ArrayList<String>(preferredTypes);
        this.binder = new ListenerBinder(new ServiceProtocol.PpgSink() {
            @Override public void onBatch(PpgBatch batch) { out.onBatch(batch); }
            @Override public void onError(HealthError error) { out.onError(error); }
            @Override public void onMalformed(String reason) { Log.w(TAG, "dropped batch: " + reason); }
            @Override public boolean wireDump() { return wireDump; }
        });
        this.client = new HealthClient(context, new HealthClient.Listener() {
            @Override public void onConnected(HealthClient c) { arm(); }
            @Override public void onConnectionFailed(String reason) { out.onConnectionFailed(reason); }
            @Override public void onServiceLost() { Log.w(TAG, "service lost; waiting for restart"); }
            @Override public void onConnectionEnded() { out.onConnectionEnded(); }
        });
    }

    /** Lets this tracker's data points reach the armed wire dump (the BP tracker only). */
    public void setWireDump(boolean on) {
        wireDump = on;
    }

    /** The tracker type in use; null before the capability check or when none is supported. */
    public String trackerType() {
        return type;
    }

    public void start() {
        synchronized (armState) {
            running = true;
        }
        client.connect();
    }

    /**
     * Code 3 (only for a listener this tracker registered), then unbind.
     *
     * The service keys listeners by appId and tracker type, so another tracker of this app may take
     * the same key right after this returns (BP taking the sensor from the apnea recording while it
     * runs on PPG_ON_DEMAND). Every tracker holds that key in {@link TrackerKeyGate#SHARED} from
     * before its code 1 until after its own code 3, and the next tracker of the same type waits for
     * it before its code 1. So no code 2 of this tracker can replace the next tracker's listener,
     * and no code 3 of it can detach that listener.
     *
     * stop() waits up to {@link #ARM_WAIT_MS} for an arm in flight. An arm still blocked in a
     * service call after that sees running == false when the call returns, sends the code 3 for a
     * registration the service accepted, and only then gives the key back and unbinds; stop() does
     * not unbind under it. Called from the arm's own thread (a listener callback), stop() does not
     * wait for itself and the arm cleans up when it ends. Who cleans up is decided under
     * {@code armState}: an arm that is still busy when stop() clears running cleans up when it
     * ends; otherwise stop() does, whether its wait timed out, was interrupted or was skipped. The
     * worker's callbacks take no lock of the callers, so waiting here cannot deadlock.
     */
    public void stop() {
        synchronized (armState) {
            running = false;
        }
        worker.shutdown(); // no new arm; an arm in flight sees running == false and cleans up
        if (Thread.currentThread() != workerThread) {
            try {
                if (!worker.awaitTermination(ARM_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    Log.w(TAG, "arm still in a service call after " + ARM_WAIT_MS
                            + " ms; it unregisters and unbinds when the call returns");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        boolean armEnds;
        synchronized (armState) {
            armEnds = armBusy; // the busy arm's finally sees running == false and runs finish()
        }
        if (!armEnds) finish();
    }

    /**
     * Code 3 if registered, give the key back, unbind. Runs once, from stop() or from the arm that
     * was busy when stop() cleared running, never while that arm is in a service call.
     */
    private void finish() {
        if (!finished.compareAndSet(false, true)) return;
        unsetIfRegistered();
        releaseKey();
        client.disconnect();
    }

    private void releaseKey() {
        String key = heldKey;
        heldKey = null;
        if (key != null) TrackerKeyGate.SHARED.release(key, this);
    }

    private void unsetIfRegistered() {
        String armed = type;
        if (!registered || armed == null || !client.isConnected()) return;
        registered = false;
        try { client.unsetEventListener(armed); } catch (Throwable t) {
            Log.w(TAG, "unset failed: " + t);
        }
    }

    private void arm() {
        try {
            worker.execute(new Runnable() {
                @Override public void run() { doArm(); }
            });
        } catch (RuntimeException rejected) {
            // stopped meanwhile
        }
    }

    private void doArm() {
        synchronized (armState) {
            if (!running) return; // stop() has cleaned up, or will: this arm is not busy
            armBusy = true;
        }
        try {
            List<String> types = client.getSupportedTrackerTypes();
            String t = ServiceProtocol.pickTrackerType(types, preferredTypes);
            if (t == null) {
                out.onUnsupported();
                return;
            }
            String held = heldKey;
            if (held != null && !held.equals(t)) releaseKey(); // re-arm picked another type
            if (TrackerKeyGate.SHARED.heldByOther(t, this)) {
                Log.i(TAG, t + " is still held by a stopped tracker; waiting for its cleanup");
            }
            if (!TrackerKeyGate.SHARED.acquire(t, this, stillRunning)) return; // stopped meanwhile
            heldKey = t;
            if (!running) return;
            type = t;
            client.createTracker(t);
            // Before code 2 and on the request-handler queue ahead of it: the service applies the
            // LED channels only when it (re)registers the tracker's sensor, so a setPpgType sent
            // after registration would not change anything until the tracker restarts. This is the
            // order the on-watch probe validated (codes 1, 8, 2).
            client.setPpgType(t, channels);
            // No lock is held here: PERMISSION_ERROR may call back on this thread. The gate key is
            // not a lock: a callback that stops this tracker only marks it, and the finally below
            // cleans up.
            client.setEventListener(t, binder);
            registered = true;
            if (!running) return;
            out.onArmed();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RemoteException e) {
            out.onConnectionFailed("transaction failed: " + e);
        } catch (RuntimeException e) {
            out.onConnectionFailed("transaction failed: " + e);
        } finally {
            boolean stopped;
            synchronized (armState) {
                armBusy = false;
                stopped = !running;
            }
            // stop() ran while this arm was busy, so it left the cleanup to this arm.
            if (stopped) finish();
        }
    }
}
