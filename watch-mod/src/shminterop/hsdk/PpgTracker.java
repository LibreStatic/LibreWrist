package shminterop.hsdk;

import android.content.Context;
import android.os.RemoteException;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
    /** How long {@link #stop} waits for an arm already past its running check to finish. */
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
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean running;
    /** True between a successful code 2 of this tracker and its code 3. */
    private volatile boolean registered;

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
        });
        this.client = new HealthClient(context, new HealthClient.Listener() {
            @Override public void onConnected(HealthClient c) { arm(); }
            @Override public void onConnectionFailed(String reason) { out.onConnectionFailed(reason); }
            @Override public void onServiceLost() { Log.w(TAG, "service lost; waiting for restart"); }
            @Override public void onConnectionEnded() { out.onConnectionEnded(); }
        });
    }

    /** The tracker type in use; null before the capability check or when none is supported. */
    public String trackerType() {
        return type;
    }

    public void start() {
        running = true;
        client.connect();
    }

    /**
     * Code 3 (only for a listener this tracker registered), then unbind.
     *
     * The service keys listeners by appId and tracker type, so another tracker of this app may
     * register the same key right after this returns (BP taking the sensor from the apnea
     * recording while it runs on PPG_ON_DEMAND). Waiting for an arm already in flight guarantees
     * that no registration of this tracker commits after stop() returns, and that its cleanup
     * cannot detach the other tracker's listener. The worker's callbacks take no lock of the
     * callers, so waiting here cannot deadlock.
     */
    public void stop() {
        running = false;
        worker.shutdown(); // no new arm; an arm in flight sees running == false and undoes itself
        try {
            if (!worker.awaitTermination(ARM_WAIT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "arm still running after " + ARM_WAIT_MS + " ms; stopping anyway");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        unsetIfRegistered();
        client.disconnect();
        worker.shutdownNow();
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
        if (!running) return;
        try {
            List<String> types = client.getSupportedTrackerTypes();
            String t = ServiceProtocol.pickTrackerType(types, preferredTypes);
            if (t == null) {
                out.onUnsupported();
                return;
            }
            type = t;
            client.createTracker(t);
            // Before code 2 and on the request-handler queue ahead of it: the service applies the
            // LED channels only when it (re)registers the tracker's sensor, so a setPpgType sent
            // after registration would not change anything until the tracker restarts. This is the
            // order the on-watch probe validated (codes 1, 8, 2).
            client.setPpgType(t, channels);
            // No lock is held here: PERMISSION_ERROR may call back on this thread.
            client.setEventListener(t, binder);
            registered = true;
            if (!running) {
                unsetIfRegistered();
                return;
            }
            out.onArmed();
        } catch (RemoteException e) {
            out.onConnectionFailed("transaction failed: " + e);
        } catch (RuntimeException e) {
            out.onConnectionFailed("transaction failed: " + e);
        }
    }
}
