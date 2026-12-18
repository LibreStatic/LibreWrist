package shminterop.shmbridge.shealth;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.samsung.android.app.shealth.wearable.connectivity.b;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Inbound half of the watch link (docs/shealth-watch-link.md): the phone bridge emulates a
 * registered watch and hands every message the watch would send to Health+ as a broadcast with
 * the extras {@code node} (the capability's connection_id), {@code path} (for example
 * {@code /samsung_health/capability} or {@code /samsung_health/wearable_message}) and {@code json}.
 *
 * <p>Runs in the :remote process, where the vendor wearable layer lives. The work is queued on one
 * worker thread, so a capability is always injected before the messages that follow it. Logs carry
 * the path and the size only.</p>
 */
public final class WatchLinkReceiver extends BroadcastReceiver {
    static final String ACTION_IN = "shminterop.shmbridge.shealth.WATCH_IN";

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shmbridge-watch-in");
        t.setDaemon(true);
        return t;
    });

    /** Open sets of big messages that arrive as parts (see {@link Chunks}). */
    private static final Chunks.Joiner JOINER = new Chunks.Joiner();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_IN.equals(intent.getAction())) return;
        final String node = intent.getStringExtra("node");
        final String path = intent.getStringExtra("path");
        String body = intent.getStringExtra("json");
        String chunkId = intent.getStringExtra(Chunks.EXTRA_ID);
        if (chunkId != null) {
            int count = intent.getIntExtra(Chunks.EXTRA_COUNT, 0);
            int index = intent.getIntExtra(Chunks.EXTRA_INDEX, -1);
            body = body == null ? null : JOINER.add(chunkId, index, count, body);
            if (body == null) {
                Log.i(WatchLink.TAG, "in part " + index + "/" + count + " held, open sets=" + JOINER.openSets());
                return;
            }
            Log.i(WatchLink.TAG, "in " + count + " parts joined, size=" + body.length());
        } else {
            JOINER.expire();
        }
        final String json = body;
        if (node == null || path == null || json == null || node.isEmpty() || path.isEmpty()) {
            Log.w(WatchLink.TAG, "in: node, path or json missing");
            return;
        }
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        WatchLink.init(app);
        final PendingResult pending = goAsync();
        try {
            WORKER.execute(() -> {
                try {
                    deliver(app, node, path, json);
                } catch (Throwable t) {
                    Log.e(WatchLink.TAG, "in " + path + " failed: " + t.getClass().getSimpleName(), t);
                } finally {
                    pending.finish();
                }
            });
        } catch (Throwable t) {
            Log.e(WatchLink.TAG, "in " + path + " not queued: " + t.getClass().getSimpleName());
            pending.finish();
        }
    }

    private static void deliver(Context app, String node, String path, String json) {
        WatchLink.ensureVendorLayer();
        if (WatchLink.PATH_CAPABILITY.equals(path)) {
            // Before the injection: Health+ may answer through the send hook while it handles it.
            WatchLink.remember(app, json);
        }
        b.i.a(node, path, json);
        Log.i(WatchLink.TAG, "in " + path + " size=" + json.length());
    }
}
