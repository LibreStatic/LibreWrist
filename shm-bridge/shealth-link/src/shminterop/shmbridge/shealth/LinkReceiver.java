package shminterop.shmbridge.shealth;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import com.samsung.android.sdk.healthdata.HealthConnectionErrorResult;
import com.samsung.android.sdk.healthdata.HealthDataStore;

import org.json.JSONArray;

/**
 * Entry point of the phone bridge to Health+ link (docs/shealth-local-sync.md, "Health+ writer").
 *
 * <p>The phone bridge sends an ordered broadcast with the extra {@code records}: a JSON array of
 * records {@code {key, rows:[{t, u, l, d, f, i, s}]}} already mapped to Samsung Health data
 * types (see {@link RecordWriter}). The receiver writes them through the Samsung Health SDK that
 * ships inside this app and answers with result code 1 and result data = JSON array of the keys
 * that are now stored. Anything else (no connection, a crash, a timeout) leaves the result code
 * at 0 and the phone retries later.</p>
 *
 * <p>Logs carry counts and keys only, never values.</p>
 */
public final class LinkReceiver extends BroadcastReceiver {
    static final String TAG = "ShmBridgeShealth";
    static final int RESULT_OK = 1;

    @Override
    public void onReceive(Context context, Intent intent) {
        final String json = intent.getStringExtra("records");
        if (json == null) return;
        final JSONArray records;
        try {
            records = new JSONArray(json);
        } catch (Exception e) {
            Log.w(TAG, "records: unreadable");
            return;
        }
        final PendingResult pending = goAsync();
        final Context app = context.getApplicationContext();
        final HandlerThread worker = new HandlerThread("shmbridge-shealth");
        worker.start();
        final Handler handler = new Handler(worker.getLooper());
        final HealthDataStore[] holder = new HealthDataStore[1];
        holder[0] = new HealthDataStore(app, new HealthDataStore.ConnectionListener() {
            @Override
            public void onConnected() {
                // await() must not run on the handler's thread, so the work gets its own thread.
                new Thread(() -> {
                    try {
                        JSONArray accepted = new RecordWriter(app, holder[0], handler).writeAll(records);
                        pending.setResult(RESULT_OK, accepted.toString(), null);
                    } catch (Throwable t) {
                        Log.e(TAG, "write failed: " + t.getClass().getSimpleName(), t);
                    } finally {
                        holder[0].disconnectService();
                        worker.quitSafely();
                        pending.finish();
                    }
                }, "shmbridge-shealth-write").start();
            }

            @Override
            public void onConnectionFailed(HealthConnectionErrorResult result) {
                Log.e(TAG, "connection failed: " + result.getErrorCode());
                worker.quitSafely();
                pending.finish();
            }

            @Override
            public void onDisconnected() {
                Log.i(TAG, "disconnected");
            }
        });
        holder[0].connectService();
    }
}
