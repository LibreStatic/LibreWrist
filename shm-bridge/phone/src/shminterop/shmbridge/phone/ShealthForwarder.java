package shminterop.shmbridge.phone;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.util.Log;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/**
 * Forwards records to Health+ (docs/shealth-local-sync.md): an ordered broadcast to the Health+
 * package, protected by the signature permission, with the records as a JSON array in the extra
 * {@code records} (format: {@link ShealthMapping}; at most {@link #MAX_RECORDS} per broadcast,
 * sent one after the other). The receiver answers with result code 1 and result data = JSON array of the accepted keys.
 *
 * <p>Names are derived from this app's own package {@code <prefix>.shmbridge.phone}: Health+ is
 * {@code <prefix>.shealth}, the action {@code <prefix>.shmbridge.shealth.IN}, the receiver
 * {@code <prefix>.shmbridge.shealth.LinkReceiver}, the permission
 * {@code <prefix>.shmbridge.permission.SHEALTH_LINK}.</p>
 */
final class ShealthForwarder implements HealthForwarder {

    static final String TAG = BridgeLink.TAG;
    static final int MAX_RECORDS = 200;
    private static final String OWN_SUFFIX = ".shmbridge.phone";

    private final Context ctx;
    private final Handler handler;
    private final String prefix;
    private final ShealthMapping mapping = new ShealthMapping();
    /** Short text of the last attempt, for the status (no values). */
    volatile String lastResult = "none";

    ShealthForwarder(Context ctx, Handler handler) {
        this.ctx = ctx;
        this.handler = handler;
        this.prefix = prefixOf(ctx);
    }

    /** Package prefix of this build: the app package without {@code .shmbridge.phone}. */
    static String prefixOf(Context ctx) {
        String pkg = ctx.getPackageName();
        return pkg.endsWith(OWN_SUFFIX) ? pkg.substring(0, pkg.length() - OWN_SUFFIX.length()) : pkg;
    }

    String healthPackage() { return prefix + ".shealth"; }

    String action() { return prefix + ".shmbridge.shealth.IN"; }

    String permission() { return prefix + ".shmbridge.permission.SHEALTH_LINK"; }

    ComponentName receiver() {
        return new ComponentName(healthPackage(), prefix + ".shmbridge.shealth.LinkReceiver");
    }

    /** Health+ is installed and has the link receiver. */
    boolean isAvailable() {
        try {
            ctx.getPackageManager().getReceiverInfo(receiver(), 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override public void forward(List<HealthRecord> records, Consumer<Collection<String>> accepted) {
        if (records.isEmpty()) return;
        if (!isAvailable()) {
            lastResult = "health+ missing";
            return;
        }
        List<List<HealthRecord>> chunks = new ArrayList<>();
        for (int i = 0; i < records.size(); i += MAX_RECORDS) {
            chunks.add(records.subList(i, Math.min(records.size(), i + MAX_RECORDS)));
        }
        sendChunk(chunks, 0, accepted);
    }

    private void sendChunk(final List<List<HealthRecord>> chunks, final int idx,
                           final Consumer<Collection<String>> accepted) {
        final List<HealthRecord> chunk = chunks.get(idx);
        final String json;
        try {
            json = mapping.toWire(chunk);
        } catch (Exception e) {
            lastResult = "encode failed";
            Log.w(TAG, "health forward: encode: " + e.getClass().getSimpleName());
            return;
        }
        Intent in = new Intent(action()).setPackage(healthPackage()).putExtra("records", json);
        try {
            ctx.sendOrderedBroadcast(in, permission(), new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    if (getResultCode() != 1) {
                        lastResult = "no answer (code " + getResultCode() + ")";
                        Log.i(TAG, "health forward: " + chunk.size() + " records, " + lastResult);
                        return;
                    }
                    List<String> keys = new ArrayList<>();
                    try {
                        JSONArray a = new JSONArray(getResultData());
                        for (int k = 0; k < a.length(); k++) keys.add(a.getString(k));
                    } catch (Exception e) {
                        lastResult = "bad answer";
                        Log.w(TAG, "health forward: unreadable answer");
                        return;
                    }
                    lastResult = keys.size() + "/" + chunk.size() + " accepted";
                    Log.i(TAG, "health forward: " + lastResult);
                    if (!keys.isEmpty()) accepted.accept(keys);
                    if (idx + 1 < chunks.size()) sendChunk(chunks, idx + 1, accepted);
                }
            }, handler, 0, null, null);
        } catch (RuntimeException e) {
            lastResult = "send failed";
            Log.w(TAG, "health forward: " + e.getClass().getSimpleName());
        }
    }
}
