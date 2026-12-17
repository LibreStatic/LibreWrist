package shminterop.shmbridge.phone;

import android.content.Context;
import android.os.Handler;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Phone side of the health channel (docs/shealth-local-sync.md). Owned by {@link CommsHub} and
 * used only from the hub thread: stores received epoch batches, and (debounced to once a minute)
 * derives records from the last 36 hours, drops the ones Health+ already accepted and hands the
 * rest to the {@link HealthForwarder}. Logs carry counts and sequence numbers, never values.
 */
final class HealthSync {

    static final String TAG = BridgeLink.TAG;
    static final long PIPELINE_MIN_INTERVAL_MS = 60_000;
    static final long WINDOW_MIN = 36 * 60;

    private final Handler handler;
    private final HealthStore store;
    private final HealthForwarder forwarder;
    private final ShealthForwarder shealth;  // null when a custom forwarder is used
    private final HealthRecords records = new HealthRecords(new SleepStager());
    private long lastRun;
    private boolean scheduled;
    private volatile long lastSeq = -1;
    private volatile int epochCount = -1;

    HealthSync(Context ctx, Handler handler) {
        this.handler = handler;
        this.store = new HealthStore(ctx);
        this.shealth = new ShealthForwarder(ctx, handler);
        this.forwarder = shealth;
    }

    /** Health+ is installed with the link receiver. */
    boolean isAvailable() {
        return shealth != null && shealth.isAvailable();
    }

    /**
     * Decodes and stores a {@code health/epochs} body in one transaction.
     * @return the batch seq to acknowledge, or -1 when the body is invalid or the store failed
     */
    long onEpochs(String json) {
        EpochCodec.Batch b;
        try {
            b = EpochCodec.decode(json);
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "health/epochs: invalid body (" + e.getMessage() + ")");
            return -1;
        }
        try {
            store.upsert(b.epochs);
            store.prune(System.currentTimeMillis());
            epochCount = store.count();
        } catch (RuntimeException e) {
            Log.w(TAG, "health/epochs: store failed (" + e.getClass().getSimpleName() + ")");
            return -1;
        }
        lastSeq = b.seq;
        Log.i(TAG, "health/epochs seq=" + b.seq + " epochs=" + b.epochs.size() + " stored=" + epochCount);
        return b.seq;
    }

    /** Runs the pipeline soon, at most once a minute. */
    void schedule() {
        if (scheduled) return;
        scheduled = true;
        long delay = Math.max(0, lastRun + PIPELINE_MIN_INTERVAL_MS - System.currentTimeMillis());
        handler.postDelayed(() -> {
            scheduled = false;
            lastRun = System.currentTimeMillis();
            runPipeline();
        }, delay);
    }

    private void runPipeline() {
        try {
            long newest = store.newestMinute();
            if (newest < 0) return;
            long from = newest - WINDOW_MIN;
            from -= Math.floorMod(from, (long) HealthRecords.BLOCK_MIN);
            List<Epoch> epochs = store.query(from, newest + 1);
            List<HealthRecord> derived = records.derive(epochs, newest, from);
            List<String> keys = new ArrayList<>();
            for (HealthRecord r : derived) keys.add(r.key);
            Set<String> unsent = store.unsent(keys);
            List<HealthRecord> todo = new ArrayList<>();
            for (HealthRecord r : derived) if (unsent.contains(r.key)) todo.add(r);
            Log.i(TAG, "health pipeline: derived " + derived.size() + ", to forward " + todo.size());
            if (todo.isEmpty()) return;
            forwarder.forward(todo, accepted -> store.markSent(accepted));
        } catch (RuntimeException e) {
            Log.w(TAG, "health pipeline: " + e.getClass().getSimpleName());
        }
    }

    /** One-line status without values (also read by StatusProvider, so no database access). */
    String status() {
        return "seq " + lastSeq + ", epochs " + epochCount
                + ", forward " + (shealth == null ? "-" : shealth.lastResult);
    }
}
