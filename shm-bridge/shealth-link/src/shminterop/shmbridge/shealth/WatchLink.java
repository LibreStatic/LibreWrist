package shminterop.shmbridge.shealth;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import com.samsung.android.app.shealth.app.helper.ContextHolder;
import com.samsung.android.app.shealth.wearable.device.e;
import com.samsung.android.app.shealth.wearable.message.a;

import org.json.JSONObject;

import java.util.List;

/**
 * Health+ side of the watch link (docs/shealth-watch-link.md): Health+ talks to the phone bridge
 * instead of the Google Play services Wearable API, and the bridge emulates a registered watch.
 *
 * <p>Inbound (watch to Health+) is {@link WatchLinkReceiver}; this class holds the shared state
 * and the outbound hook. The smali hook in the vendor send handler (patch
 * {@code shealth-watch-link}) calls {@link #send} for every message Health+ queues for a node;
 * a message for our emulated node leaves as an explicit broadcast to the phone bridge and is
 * consumed, any other node (a real Wear OS watch) is left to the stock code.</p>
 *
 * <p>Nothing here throws into Health+, and logs carry the path, the sequence number and the size
 * only, never payload values.</p>
 */
public final class WatchLink {
    static final String TAG = "ShmBridgeWatch";

    /** Path of the capability message that registers the emulated watch. */
    static final String PATH_CAPABILITY = "/samsung_health/capability";

    // Phone bridge side (the receiver is declared and guarded by the bridge).
    static final String BRIDGE_PACKAGE = "shminterop.shmbridge.phone";
    static final String BRIDGE_RECEIVER = "shminterop.shmbridge.phone.WatchOutReceiver";
    static final String ACTION_OUT = "shminterop.shmbridge.phone.WATCH_OUT";
    static final String PERMISSION = "shminterop.shmbridge.permission.SHEALTH_LINK";

    private static final String PREFS = "shmbridge_watch_link";
    private static final String KEY_NODE = "node";
    private static final String KEY_DEVICE = "device";

    private static volatile Context appContext;
    private static volatile String node; // cached connection_id of the emulated watch
    private static boolean nodeLoaded;
    private static boolean vendorReady;

    private WatchLink() {}

    /** Remembers an application context for sends that happen before any receiver ran. */
    public static void init(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        appContext = app != null ? app : context;
    }

    /**
     * Brings the vendor wearable layer up without Google Play services: the device registry (which
     * builds the connection state helper and the capability listeners) and the message manager
     * (which installs the inbound message listener). Call it on a worker thread.
     */
    static synchronized void ensureVendorLayer() {
        if (vendorReady) return;
        e.h();
        a.c();
        vendorReady = true;
    }

    /** Stores the capability's connection id and device id as the emulated node. */
    static void remember(Context context, String capabilityJson) {
        try {
            JSONObject o = new JSONObject(capabilityJson);
            String connectionId = o.optString("connection_id", "");
            String deviceId = o.optString("device_id", "");
            if (connectionId.isEmpty() || deviceId.isEmpty()) {
                Log.w(TAG, "capability: connection_id or device_id missing");
                return;
            }
            prefs(context).edit().putString(KEY_NODE, connectionId).putString(KEY_DEVICE, deviceId).apply();
            synchronized (WatchLink.class) {
                node = connectionId;
                nodeLoaded = true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "capability: unreadable (" + t.getClass().getSimpleName() + ")");
        }
    }

    /**
     * Called from the vendor send handler for every queued message. Returns true when the message
     * was for our emulated node and has been handed to the phone bridge (the stock code must not
     * send it again), false for any other node.
     */
    public static boolean send(String nodeId, String path, String json, int seq) {
        try {
            if (nodeId == null || nodeId.isEmpty()) return false;
            Context context = context();
            if (context == null) return false;
            String ours = ownNode(context);
            if (ours == null || !ours.equals(nodeId)) return false;
            // One binder transaction carries about 1 MB per process, so a big payload goes as parts,
            // one broadcast each, sent in turn from this thread: sendBroadcast returns only after the
            // system took the part, so at most one part is in flight and no pacing is needed.
            List<String> parts = Chunks.split(json);
            String chunkId = parts.size() > 1 ? Chunks.newId() : null;
            for (int n = 0; n < parts.size(); n++) {
                Intent i = new Intent(ACTION_OUT);
                i.setClassName(BRIDGE_PACKAGE, BRIDGE_RECEIVER);
                i.putExtra("node", nodeId);
                i.putExtra("path", path == null ? "" : path);
                i.putExtra("json", parts.get(n));
                i.putExtra("seq", seq);
                if (chunkId != null) {
                    i.putExtra(Chunks.EXTRA_ID, chunkId);
                    i.putExtra(Chunks.EXTRA_INDEX, n);
                    i.putExtra(Chunks.EXTRA_COUNT, parts.size());
                }
                context.sendBroadcast(i, PERMISSION);
            }
            Log.i(TAG, "out " + path + " seq=" + seq + " size=" + (json == null ? 0 : json.length())
                    + (parts.size() > 1 ? " parts=" + parts.size() : ""));
            return true;
        } catch (Throwable t) {
            // Consumed or not, Health+ must keep running; a failed handoff reads as a lost message.
            Log.w(TAG, "out failed: " + t.getClass().getSimpleName());
            return nodeId != null && nodeId.equals(node);
        }
    }

    private static Context context() {
        Context c = appContext;
        if (c != null) return c;
        try {
            // Set by Application.onCreate in every process, so it is also there in :remote.
            c = ContextHolder.getContext();
        } catch (Throwable ignored) {
            c = null;
        }
        if (c != null) init(c);
        return c;
    }

    private static String ownNode(Context context) {
        synchronized (WatchLink.class) {
            if (!nodeLoaded) {
                node = prefs(context).getString(KEY_NODE, null);
                nodeLoaded = true;
            }
            return node;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
