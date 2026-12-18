package shminterop.shmbridge.phone;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.util.Log;

/**
 * The watch link on the phone side (docs/shealth-watch-link.md): the bridge emulates a registered
 * Galaxy Watch toward Health+. It registers the watch with a capability message and answers the
 * messages Health+ sends to it ({@link WatchOutReceiver}); the logic is in the pure classes
 * {@link WatchState}, {@link WatchDispatcher} and {@link WatchEnvelope}, this class is the Android
 * glue (broadcasts, preferences, timers).
 *
 * <p>Names derive from this app's package {@code <prefix>.shmbridge.phone}: Health+ is
 * {@code <prefix>.shealth}, its receiver {@code <prefix>.shmbridge.shealth.WatchLinkReceiver}, the
 * action {@code <prefix>.shmbridge.shealth.WATCH_IN}, the permission
 * {@code <prefix>.shmbridge.permission.SHEALTH_LINK}. Logs (tag {@code ShmBridgeWatch}) carry
 * paths, sequence numbers and sizes only.</p>
 *
 * <p>The capability is sent when the link to the watch comes up, when the link service starts
 * (if a watch MAC is known), every {@link #PERIOD_MS} while the service runs (Health+'s
 * {@code :remote} process loses its in-memory connected list when it restarts), and when Health+
 * asks for it.</p>
 */
final class ShealthWatch implements WatchDispatcher.Sink, WatchDispatcher.Identity {

    static final String TAG = "ShmBridgeWatch";
    static final String PREFS = "watch_link";
    static final long PERIOD_MS = 30L * 60_000L;

    private final Context ctx;
    private final Handler handler;
    private final String prefix;
    private final WatchState state;
    private final WatchDispatcher dispatcher;
    private final WatchSyncHandler sync;
    private volatile boolean running;
    private volatile long lastSendAt;
    /** Short text of the last capability attempt, for the status (no values). */
    private volatile String lastResult = "none";
    private final Runnable periodic = new Runnable() {
        @Override public void run() {
            if (!running) return;
            sendCapability("periodic");
            handler.postDelayed(this, PERIOD_MS);
        }
    };

    ShealthWatch(Context ctx, Handler handler) {
        this.ctx = ctx;
        this.handler = handler;
        this.prefix = ShealthForwarder.prefixOf(ctx);
        final SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        WatchState.Store store = new WatchState.Store() {
            @Override public String get(String key) { return sp.getString(key, null); }
            @Override public void put(String key, String value) { sp.edit().putString(key, value).apply(); }
        };
        this.state = new WatchState(store);
        this.dispatcher = new WatchDispatcher(this, this, s -> Log.i(TAG, s));
        this.sync = new WatchSyncHandler(store, s -> Log.i(TAG, s), dispatcher::sendRequest,
                state::deviceId, System::currentTimeMillis,
                t -> java.util.TimeZone.getDefault().getOffset(t),
                () -> java.util.UUID.randomUUID().toString());
        registerHandlers();
    }

    /**
     * The place to plug features in: one {@link WatchMessageHandler} per envelope {@code receiver},
     * for example {@code dispatcher.register("<receiver of the Running coach>", new ...Handler())}.
     * Registered: the Running coach ({@link RunningCoachHandler}) and the data sync
     * ({@link WatchSyncHandler}); every other message is logged and dropped.
     */
    private void registerHandlers() {
        dispatcher.register(RunningCoachHandler.RECEIVER, new RunningCoachHandler(s -> Log.i(TAG, s), sync));
        dispatcher.register(WatchSyncHandler.RECEIVER, sync);
    }

    WatchDispatcher dispatcher() { return dispatcher; }

    @Override public String healthPackage() { return prefix + ".shealth"; }

    private ComponentName receiver() {
        return new ComponentName(healthPackage(), prefix + ".shmbridge.shealth.WatchLinkReceiver");
    }

    private String actionIn() { return prefix + ".shmbridge.shealth.WATCH_IN"; }

    private String permission() { return prefix + ".shmbridge.permission.SHEALTH_LINK"; }

    /** Health+ is installed and has the watch link receiver. */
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

    // ---------------------------------------------------------------- triggers

    /** The link service is up: send the capability if a watch is known and repeat it periodically. */
    void start() {
        if (running) return;
        running = true;
        handler.post(() -> {
            if (state.mac() != null) sendCapability("service start");
        });
        handler.postDelayed(periodic, PERIOD_MS);
    }

    void stop() {
        running = false;
        handler.removeCallbacks(periodic);
    }

    /** The RFCOMM link to the watch came up (any thread). */
    void onLinkUp(final String peerAddress) {
        handler.post(() -> {
            if (!state.rememberMac(peerAddress)) {
                Log.i(TAG, "link up: no usable watch address");
                return;
            }
            sendCapability("link up");
        });
    }

    // ---------------------------------------------------------------- send

    @Override public String deviceId() { return state.deviceId(); }

    /** Sends the capability (registers the emulated watch). False when nothing was sent. */
    @Override public boolean sendCapability(String reason) {
        String json = state.capabilityJson(bluetoothName());
        if (json == null) {
            lastResult = "no watch mac";
            Log.i(TAG, "capability (" + reason + "): no watch address known yet, not registering");
            return false;
        }
        if (!isAvailable()) {
            lastResult = "health+ missing";
            Log.i(TAG, "capability (" + reason + "): Health+ with the watch link not installed");
            return false;
        }
        boolean ok = send(WatchDispatcher.PATH_CAPABILITY, json);
        lastSendAt = System.currentTimeMillis();
        lastResult = ok ? "sent (" + reason + ")" : "send failed";
        Log.i(TAG, "capability (" + reason + "): " + (ok ? "sent" : "send failed") + " size=" + json.length());
        return ok;
    }

    /** WATCH_IN broadcast to Health+, node = our connection id. */
    @Override public boolean send(String path, String json) {
        if (!isAvailable()) return false;
        try {
            // A big payload goes as parts, one broadcast each, in turn from this thread: sendBroadcast
            // returns only after the system took the part, so one part is in flight at a time.
            java.util.List<String> parts = WatchChunks.split(json);
            String chunkId = parts.size() > 1 ? WatchChunks.newId() : null;
            for (int n = 0; n < parts.size(); n++) {
                Intent in = new Intent(actionIn()).setComponent(receiver())
                        .putExtra("node", state.connectionId()).putExtra("path", path)
                        .putExtra("json", parts.get(n));
                if (chunkId != null) {
                    in.putExtra(WatchChunks.EXTRA_ID, chunkId)
                            .putExtra(WatchChunks.EXTRA_INDEX, n)
                            .putExtra(WatchChunks.EXTRA_COUNT, parts.size());
                }
                ctx.sendBroadcast(in, permission());
            }
            if (parts.size() > 1) Log.i(TAG, "send " + path + " size=" + json.length() + " parts=" + parts.size());
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "send " + path + ": " + e.getClass().getSimpleName());
            return false;
        }
    }

    /** Real Bluetooth name of the linked watch (only used as {@code bluetooth_name}); may be null. */
    private String bluetoothName() {
        String mac = state.mac();
        if (mac == null) return null;
        try {
            BluetoothManager bm = ctx.getSystemService(BluetoothManager.class);
            BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
            return ad == null ? null : ad.getRemoteDevice(mac).getName();
        } catch (RuntimeException e) {  // SecurityException, IllegalArgumentException
            return null;
        }
    }

    // ---------------------------------------------------------------- inbound (Health+ to watch)

    /** One WATCH_OUT broadcast (any worker thread, may block briefly). */
    void onOut(String node, String path, String json, int seq) {
        if (node != null && !node.isEmpty() && !node.equals(state.connectionId())) {
            Log.i(TAG, "out " + path + " seq=" + seq + ": unknown node, dropped");
            return;
        }
        dispatcher.dispatch(path, json, seq);
    }

    // ---------------------------------------------------------------- debugging

    /** Ids, whether a MAC is known, the last send and the sync state (no MAC, no values). */
    String dump() {
        long at = lastSendAt;
        return "device_id=" + state.deviceId() + " connection_id=" + state.connectionId()
                + " mac " + (state.mac() != null ? "known" : "unknown")
                + "; health+ link " + (isAvailable() ? "available" : "missing")
                + "; service " + (running ? "running" : "stopped")
                + "; last send " + (at == 0 ? "never" : ((System.currentTimeMillis() - at) / 1000) + " s ago")
                + " (" + lastResult + ")"
                + "; " + sync.status();
    }
}
