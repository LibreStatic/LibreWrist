package shminterop.shmbridge.watch;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import shminterop.shmbridge.common.Hello;
import shminterop.shmbridge.common.LinkPolicy;
import shminterop.shmbridge.common.LinkStatus;

/**
 * Watch side of the {@code /__bridge__/} channel (contract: docs/architecture.md).
 *
 * <p>Receives the channel's frames from {@link FrameMux} (RFCOMM session) or injected by
 * debugging ({@code DEBUG_RECV}), and dispatches them on its own thread to
 * {@link BridgeNotifier}, {@link AlarmMirror} and {@link CallMirror}. Sends to the phone
 * go out on another thread (an RFCOMM write may block) as a complete mux frame.</p>
 *
 * <p>Privacy: only path, id, package and lengths go in the log; never bodies,
 * names or numbers.</p>
 *
 * <p>Authorization ({@link LinkPolicy}): until the phone's hello arrives only hello goes either
 * way; afterwards a path passes only when its capability is in own ∩ phone caps, both for frames
 * received and for frames sent. Debug injection and DEBUG_SEND (shell only) bypass it.</p>
 */
public final class BridgeHub {

    public static final String TAG = "SHMBridgeComms";
    static final String P = FrameMux.BRIDGE_PREFIX;
    /** Cap on JSON per frame from the contract. */
    static final int MAX_JSON = 64 * 1024;
    /** A peer hello that arrives within this window after ours is taken as a
     *  reply and is not answered (avoids hello ping-pong whatever the other
     *  end's policy). */
    static final long HELLO_ECHO_WINDOW_MS = 3000;

    private static volatile BridgeHub instance;

    public static BridgeHub get(Context ctx) {
        BridgeHub h = instance;
        if (h == null) {
            synchronized (BridgeHub.class) {
                h = instance;
                if (h == null) {
                    h = new BridgeHub(ctx.getApplicationContext());
                    instance = h;
                }
            }
        }
        return h;
    }

    private final Context ctx;
    private final ExecutorService inbound = Executors.newSingleThreadExecutor(named("bridge-hub-in"));
    private final ExecutorService outbound = Executors.newSingleThreadExecutor(named("bridge-hub-out"));
    private volatile FrameMux mux;
    private volatile HealthOutbox healthOutbox;
    /** Protocol of the current session: 1 legacy, 2 secure (TLS). */
    private volatile int sessionProto = 1;
    private volatile long lastHelloSentAt;
    public volatile boolean peerHello;
    public volatile String peerRole;
    /** Session authorization: own caps, the phone's hello, effective caps. */
    final LinkPolicy policy = new LinkPolicy(LinkPolicy.ROLE_WATCH);

    private BridgeHub(Context ctx) {
        this.ctx = ctx;
        try { BridgeNotifier.ensureFixedChannels(ctx); } catch (Throwable t) { Log.w(TAG, "channels: " + t); }
        policy.setOwnCaps(ownCaps());
    }

    public boolean isLinked() { FrameMux m = mux; return m != null && !m.isClosed(); }

    /** Closes the live session, if any (the link loop reconnects in the current mode). */
    void closeSession(String reason) {
        FrameMux m = mux;
        if (m != null) m.close(reason);
    }

    // ------------------------------------------------------------------ mux events

    void onSessionOpen(FrameMux m, int proto) {
        mux = m;
        sessionProto = proto;
        peerHello = false;
        policy.reset();
        policy.setOwnCaps(ownCaps());
        healthOutbox().resetInFlight();
        Log.i(TAG, "session open: sending hello");
        sendHello();
        sendPendingHealth();
    }

    void onSessionClosed(FrameMux m, String reason) {
        if (mux == m) mux = null;
        peerHello = false;
        policy.reset();
        healthOutbox().resetInFlight();
        Log.i(TAG, "session closed: " + reason);
    }

    /**
     * Mux reader thread. A hello is validated right here, before the next frame header is read, so
     * the session's frame limit is raised in order; everything goes on to the hub thread, where
     * frames are checked against the policy.
     */
    void onBridgeFrame(FrameMux m, final String path, final byte[] data) {
        if ((P + LinkPolicy.HELLO).equals(path)) {
            Hello h = parseHello(data);
            String why = policy.acceptHello(h, sessionProto);
            if (why != null) {
                Log.w(TAG, "rx hello refused: " + why);
                // On a secure link a wrong hello (e.g. v1 inside TLS) ends the session: no downgrade.
                if (sessionProto >= 2) m.close("hello refused: " + why);
                return;
            }
            RfcommLink.LINK.peerHello(h);
            m.maxFrame(LinkPolicy.MAX_FRAME);
        }
        dispatchAsync(path, data, false);
    }

    /** A hello frame as {@link Hello}; null when it is not valid JSON. */
    static Hello parseHello(byte[] data) {
        try {
            JSONObject o = new JSONObject(new String(data, StandardCharsets.UTF_8));
            List<String> caps = new ArrayList<>();
            JSONArray ca = o.optJSONArray("caps");
            if (ca != null) for (int i = 0; i < ca.length(); i++) caps.add(ca.optString(i, ""));
            return Hello.of(o.optInt("v", 0), o.optString("role", ""), o.optInt("app", -1),
                    o.optInt("proto", 0), caps);
        } catch (Exception e) {
            return null;
        }
    }

    /** Own capabilities: notifications and calls always, alarms when alarm sync is on, health
     *  always (this build supports it; the phone's {@code health/config} decides whether the
     *  collector runs and whether epochs are sent). */
    private List<String> ownCaps() {
        List<String> caps = new ArrayList<>();
        caps.add(LinkPolicy.NOTIF);
        if (AlarmMirror.syncEnabled(ctx)) caps.add(LinkPolicy.ALARM);
        caps.add(LinkPolicy.CALL);
        caps.add(LinkPolicy.HEALTH);
        return caps;
    }

    /** Alarm sync was switched: new own caps, and a new hello so the phone agrees on them. */
    void ownCapsChanged() {
        policy.setOwnCaps(ownCaps());
        if (isLinked()) sendHello();
    }

    /** Debugging: injects a frame as if it came from the phone. */
    public void inject(String path, String json) {
        byte[] d = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
        dispatchAsync(path, d, true);
    }

    private void dispatchAsync(final String path, final byte[] data, final boolean debug) {
        inbound.execute(new Runnable() {
            @Override public void run() {
                try {
                    dispatch(path, data, debug);
                } catch (Throwable t) {
                    Log.w(TAG, "dispatch " + path + " len=" + data.length + ": " + t);
                }
            }
        });
    }

    private void dispatch(String path, byte[] data, boolean debug) throws Exception {
        if (FrameMux.PING_PATH.equals(path)) return; // channel keepalive: no log
        Log.i(TAG, (debug ? "rx(debug) " : "rx ") + path + " len=" + data.length);
        if (data.length > MAX_JSON) {
            Log.w(TAG, "dropped " + path + ": len=" + data.length + " > " + MAX_JSON);
            return;
        }
        if (!debug) {
            LinkPolicy.Verdict v = policy.incoming(LinkPolicy.sub(path));
            if (v != LinkPolicy.Verdict.ALLOW) {
                Log.i(TAG, "rx " + path + " dropped: " + v);
                return;
            }
        }
        if (!path.startsWith(P)) {
            Log.w(TAG, "path outside the channel: " + path);
            return;
        }
        String sub = path.substring(P.length());
        JSONObject j = data.length == 0 ? new JSONObject()
                : new JSONObject(new String(data, StandardCharsets.UTF_8));
        switch (sub) {
            case "hello":
                if (debug) {  // injected: record it as if it came from the phone
                    String why = policy.acceptHello(parseHello(data), sessionProto);
                    if (why != null) { Log.w(TAG, "debug hello refused: " + why); return; }
                }
                onPeerHello(j);
                break;
            case "notif/post":
                BridgeNotifier.post(ctx, j);
                break;
            case "notif/remove":
                BridgeNotifier.remove(ctx, j.optString("id", ""), j.optString("why", ""));
                break;
            case "notif/sync":
                JSONArray ids = j.optJSONArray("ids");
                java.util.Set<String> keep = new java.util.HashSet<>();
                if (ids != null) for (int i = 0; i < ids.length(); i++) keep.add(ids.optString(i));
                BridgeNotifier.sync(ctx, keep);
                break;
            case "alarm/next":
                AlarmMirror.setNext(ctx, j.isNull("t") ? null : j.optLong("t", 0));
                break;
            case "alarm/ring":
                AlarmMirror.onPhoneRing(ctx, j.optString("id", ""), str(j, "label"),
                        j.optBoolean("canSnooze", true));
                break;
            case "alarm/stop":
                AlarmMirror.onPhoneStop(ctx, j.optString("id", ""));
                break;
            case "call/state":
                CallMirror.onState(ctx, j.optString("s", ""), str(j, "name"));
                break;
            case P_HEALTH_CONFIG:
                setHealthEnabled(j.optBoolean("on", false));
                break;
            case P_HEALTH_ACK: {
                long seq = j.optLong("seq", -1);
                if (seq < 0) break;
                healthOutbox().ack(seq);
                Log.i(TAG, "health: ack seq=" + seq);
                sendPendingHealth();
                break;
            }
            default:
                Log.i(TAG, "unhandled path: " + path);
        }
    }

    private void onPeerHello(JSONObject j) {
        peerRole = j.optString("role", "?");
        boolean first = !peerHello;
        peerHello = true;
        Log.i(TAG, "peer hello: role=" + peerRole + " v=" + j.optInt("v", 0)
                + " caps=" + j.optJSONArray("caps"));
        CallMirror.flushPulled(this);
        sendPendingHealth();
        // The channel state (notif/sync, alarm/next) is resent by the phone on receiving
        // our hello. We answer its hello unless it is an echo of ours.
        if (System.currentTimeMillis() - lastHelloSentAt > HELLO_ECHO_WINDOW_MS) {
            sendHello();
        } else if (first) {
            Log.i(TAG, "peer hello taken as a reply to ours");
        }
    }

    private void sendHello() {
        try {
            JSONObject h = new JSONObject();
            int v = sessionProto;
            h.put("v", v);
            h.put("role", "watch");
            h.put("app", versionCode());
            // A legacy hello tells the phone this build can do better (v1 peers ignore the key).
            if (v < LinkStatus.PROTO) h.put("proto", LinkStatus.PROTO);
            JSONArray caps = new JSONArray();
            for (String c : policy.ownCaps()) caps.put(c);
            h.put("caps", caps);
            lastHelloSentAt = System.currentTimeMillis();
            send("hello", h);
        } catch (Exception e) {
            Log.w(TAG, "hello: " + e);
        }
    }

    private int versionCode = -2;

    private int versionCode() {
        if (versionCode == -2) {
            try {
                versionCode = (int) ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).getLongVersionCode();
            } catch (Exception e) {
                versionCode = -1;
            }
        }
        return versionCode;
    }

    // ------------------------------------------------------------------ health (docs/shealth-local-sync.md)

    /** Sub-paths under {@link #P}; epochs go watch to phone, config and ack come from the phone. */
    static final String P_HEALTH_CONFIG = "health/config";
    static final String P_HEALTH_ACK = "health/ack";
    static final String P_HEALTH_EPOCHS = "health/epochs";
    static final String HEALTH_PREFS = "bridge_health";
    static final String K_HEALTH_ON = "on";

    /** The phone enabled the health capability (set only by {@code health/config}). */
    static boolean healthEnabled(Context c) {
        return c.getSharedPreferences(HEALTH_PREFS, Context.MODE_PRIVATE).getBoolean(K_HEALTH_ON, false);
    }

    HealthOutbox healthOutbox() {
        HealthOutbox o = healthOutbox;
        if (o == null) {
            synchronized (this) {
                o = healthOutbox;
                if (o == null) {
                    o = new HealthOutbox(new File(ctx.getFilesDir(), "health/outbox"));
                    healthOutbox = o;
                }
            }
        }
        return o;
    }

    private void setHealthEnabled(boolean on) {
        SharedPreferences sp = ctx.getSharedPreferences(HEALTH_PREFS, Context.MODE_PRIVATE);
        boolean was = sp.getBoolean(K_HEALTH_ON, false);
        sp.edit().putBoolean(K_HEALTH_ON, on).apply();
        Log.i(TAG, "health: config on=" + on + (was == on ? " (unchanged)" : ""));
        if (on) {
            HealthCollectorService.start(ctx);
            sendPendingHealth();
        } else {
            HealthCollectorService.stop(ctx);
        }
    }

    /**
     * Sends the outbox batches that are not in flight yet (oldest first, at most
     * {@link HealthOutbox#IN_FLIGHT_LIMIT} unacknowledged). No-op without a link, before the
     * phone's hello (the path needs the effective health capability) or with health off.
     */
    public void sendPendingHealth() {
        if (!healthEnabled(ctx) || !isLinked()) return;
        if (policy.outgoing(P_HEALTH_EPOCHS) != LinkPolicy.Verdict.ALLOW) return;
        outbound.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (!healthEnabled(ctx) || !isLinked()) return;
                    if (policy.outgoing(P_HEALTH_EPOCHS) != LinkPolicy.Verdict.ALLOW) return;
                    List<HealthOutbox.Batch> batches = healthOutbox().nextToSend(HealthOutbox.IN_FLIGHT_LIMIT);
                    for (HealthOutbox.Batch b : batches) {
                        Log.i(TAG, "health: tx seq=" + b.seq + " epochs=" + b.count);
                        send(P_HEALTH_EPOCHS, b.body);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "health: send pending: " + t);
                }
            }
        });
    }

    // ------------------------------------------------------------------ send

    /** Sends {@code /__bridge__/<sub>} (or a full path) to the phone, in the background. */
    public void send(String subOrPath, JSONObject json) {
        send(subOrPath, json == null ? "{}" : json.toString());
    }

    public void send(String subOrPath, final String json) {
        send(subOrPath, json, false);
    }

    /** DEBUG_SEND (shell only): sends without the policy check. */
    void sendDebug(String subOrPath, String json) {
        send(subOrPath, json, true);
    }

    private void send(String subOrPath, final String json, boolean debug) {
        final String path = subOrPath.startsWith(P) ? subOrPath : P + subOrPath;
        if (!debug) {
            LinkPolicy.Verdict v = policy.outgoing(LinkPolicy.sub(path));
            if (v != LinkPolicy.Verdict.ALLOW) {
                Log.i(TAG, "tx " + path + " not sent: " + v);
                return;
            }
        }
        final byte[] d = (json == null ? "{}" : json).getBytes(StandardCharsets.UTF_8);
        if (d.length > MAX_JSON) {
            Log.w(TAG, "tx dropped " + path + ": len=" + d.length + " > " + MAX_JSON);
            return;
        }
        outbound.execute(new Runnable() {
            @Override public void run() {
                FrameMux m = mux;
                if (m == null || m.isClosed()) {
                    Log.i(TAG, "tx without link, dropped: " + path + " len=" + d.length);
                    return;
                }
                try {
                    m.sendBridge(path, d);
                    Log.i(TAG, "tx " + path + " len=" + d.length);
                } catch (Exception e) {
                    Log.w(TAG, "tx " + path + " failed: " + e);
                }
            }
        });
    }

    /** Optional string: null if missing, JSON null or empty (optString would give "null"). */
    static String str(JSONObject j, String k) {
        if (j == null || j.isNull(k)) return null;
        String v = j.optString(k, null);
        return v == null || v.isEmpty() ? null : v;
    }

    static JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
        } catch (Exception ignored) {}
        return o;
    }

    private static ThreadFactory named(final String name) {
        return new ThreadFactory() {
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, name);
                t.setDaemon(true);
                return t;
            }
        };
    }
}
