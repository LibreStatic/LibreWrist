package shminterop.shmbridge.phone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Messages Health+ sends to the emulated watch (docs/shealth-watch-link.md): explicit broadcast,
 * action {@code <prefix>.shmbridge.phone.WATCH_OUT}, extras {@code node}, {@code path},
 * {@code json} and {@code seq}. Exported but guarded by the signature permission
 * {@code SHEALTH_LINK}, so only Health+ (same signature) can call it. It returns at once and
 * hands the work to one worker thread (messages stay in order). A big {@code json} arrives as
 * parts ({@link WatchChunks}); the message is processed once, when its last part is in.
 */
public class WatchOutReceiver extends BroadcastReceiver {

    static final String ACTION = "shminterop.shmbridge.phone.WATCH_OUT";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "bridge-watch-out");
        t.setDaemon(true);
        return t;
    });

    /** Open sets of big messages that arrive as parts (see {@link WatchChunks}). */
    private static final WatchChunks.Joiner JOINER = new WatchChunks.Joiner();

    @Override
    public void onReceive(final Context ctx, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) return;
        final String node = intent.getStringExtra("node");
        final String path = intent.getStringExtra("path");
        String body = intent.getStringExtra("json");
        final int seq = intent.getIntExtra("seq", 0);
        String chunkId = intent.getStringExtra(WatchChunks.EXTRA_ID);
        if (chunkId != null) {
            int count = intent.getIntExtra(WatchChunks.EXTRA_COUNT, 0);
            int index = intent.getIntExtra(WatchChunks.EXTRA_INDEX, -1);
            body = body == null ? null : JOINER.add(chunkId, index, count, body);
            if (body == null) {
                Log.i(ShealthWatch.TAG, "out part " + index + "/" + count + " seq=" + seq
                        + " held, open sets=" + JOINER.openSets());
                return;
            }
            Log.i(ShealthWatch.TAG, "out " + count + " parts joined seq=" + seq + " size=" + body.length());
        } else {
            JOINER.expire();
        }
        final String json = body;
        final Context app = ctx.getApplicationContext();
        final PendingResult pr = goAsync();
        try {
            WORKER.execute(() -> {
                try {
                    CommsHub.get(app).watch().onOut(node, path, json, seq);
                } catch (RuntimeException e) {
                    Log.w(ShealthWatch.TAG, "out failed: " + e.getClass().getSimpleName());
                } finally {
                    pr.finish();
                }
            });
        } catch (RuntimeException e) {
            pr.finish();
        }
    }
}
