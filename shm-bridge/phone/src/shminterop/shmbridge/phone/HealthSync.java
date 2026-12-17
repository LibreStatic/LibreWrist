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
 * derives records from the last {@link #CATCHUP_MIN} minutes (the watch outbox keeps unsent
 * batches up to 7 days; HR and steps over the whole range, sleep staged in 36 h windows stepping
 * back by 24 h), drops the ones Health+ already accepted and hands the rest to the
 * {@link HealthForwarder}. Logs carry counts and sequence numbers, never values.
 */
final class HealthSync {

    static final String TAG = BridgeLink.TAG;
    static final long PIPELINE_MIN_INTERVAL_MS = 60_000;
    /** 7 days of unsent outbox batches + 1 day margin (docs/shealth-local-sync.md). */
    static final long CATCHUP_MIN = 8 * 24 * 60;

    private final Handler handler;
    private final HealthStore store;
    private final HealthForwarder forwarder;
    private final ShealthForwarder shealth;  // null when a custom forwarder is used
    private final HealthRecords records = new HealthRecords(new SleepStager());
    private long lastRun;
    private boolean scheduled;
    private Runnable pendingRun;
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
        pendingRun = () -> {
            scheduled = false;
            pendingRun = null;
            lastRun = System.currentTimeMillis();
            runPipeline();
        };
        handler.postDelayed(pendingRun, delay);
    }

    /** Runs the pipeline now, bypassing the 1-minute debounce (debug hook). */
    void runNow() {
        if (pendingRun != null) handler.removeCallbacks(pendingRun);
        pendingRun = null;
        scheduled = false;
        lastRun = System.currentTimeMillis();
        runPipeline();
    }

    private void runPipeline() {
        try {
            long newest = store.newestMinute();
            if (newest < 0) {
                Log.i(TAG, "health pipeline: store empty");
                return;
            }
            long from = Math.max(store.oldestMinute(), newest - CATCHUP_MIN);
            from -= Math.floorMod(from, (long) HealthRecords.BLOCK_MIN);
            List<Epoch> epochs = store.query(from, newest + 1);
            List<HealthRecord> derived = records.deriveCatchUp(epochs, newest, from);
            List<String> keys = new ArrayList<>();
            for (HealthRecord r : derived) keys.add(r.key);
            Set<String> unsent = store.unsent(keys);
            List<HealthRecord> todo = new ArrayList<>();
            for (HealthRecord r : derived) if (unsent.contains(r.key)) todo.add(r);
            Log.i(TAG, "health pipeline: epochs " + epochs.size() + ", derived " + derived.size()
                    + ", to forward " + todo.size());
            if (todo.isEmpty()) return;
            forwarder.forward(todo, accepted -> store.markSent(accepted));
        } catch (RuntimeException e) {
            Log.w(TAG, "health pipeline: " + e.getClass().getSimpleName());
        }
    }

    /** Store counts for the debug hook: epochs, minute range, sent keys per kind (no values). */
    String dump() {
        int epochs = store.count();
        long oldest = store.oldestMinute(), newest = store.newestMinute();
        int[] sent = store.sentCounts();
        String range = epochs == 0 ? "none" : oldest + ".." + newest;
        return "epochs " + epochs + ", minutes " + range + ", sent hr=" + sent[0]
                + " steps=" + sent[1] + " sleep=" + sent[2];
    }

    /** One-line status without values (also read by StatusProvider, so no database access). */
    String status() {
        return "seq " + lastSeq + ", epochs " + epochCount
                + ", forward " + (shealth == null ? "-" : shealth.lastResult);
    }
}
