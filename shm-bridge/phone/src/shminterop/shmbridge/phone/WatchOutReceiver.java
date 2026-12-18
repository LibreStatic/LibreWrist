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
 * hands the work to one worker thread (messages stay in order).
 */
public class WatchOutReceiver extends BroadcastReceiver {

    static final String ACTION = "shminterop.shmbridge.phone.WATCH_OUT";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "bridge-watch-out");
        t.setDaemon(true);
        return t;
    });

    @Override
    public void onReceive(final Context ctx, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) return;
        final String node = intent.getStringExtra("node");
        final String path = intent.getStringExtra("path");
        final String json = intent.getStringExtra("json");
        final int seq = intent.getIntExtra("seq", 0);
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
