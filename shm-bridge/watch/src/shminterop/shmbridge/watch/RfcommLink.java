package shminterop.shmbridge.watch;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;

import java.io.Closeable;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import javax.net.ssl.SSLEngine;

import shminterop.shmbridge.common.AndroidIdentity;
import shminterop.shmbridge.common.AndroidPrefs;
import shminterop.shmbridge.common.AssociationStore;
import shminterop.shmbridge.common.BridgeTls;
import shminterop.shmbridge.common.LinkPolicy;
import shminterop.shmbridge.common.LinkStatus;
import shminterop.shmbridge.common.TlsChannel;

/**
 * Direct RFCOMM session to the phone, driven by {@link FrameMux}: the {@code /__bridge__/}
 * channel (notifications, alarms, calls) is served in-process by {@link BridgeHub}.
 *
 * <p>Wear OS only lets incoming connections through to system processes (adbd), not to app
 * sockets, so the watch connects outward over RFCOMM (allowed) to the server the phone
 * bridge ({@code BridgeLink.rfcomm()}) keeps open. The link reconnects with backoff whenever it
 * drops. What it does depends on the association ({@link AssociationStore}):</p>
 * <ul>
 *   <li><b>Associated</b> (a phone key is pinned): protocol 2 only. It dials the last authenticated
 *   phone and the CDM-associated devices first, then the other bonded devices; secure RFCOMM on
 *   {@link BridgeTls#UUID_V2_SECURE}, falling back to insecure RFCOMM on
 *   {@link BridgeTls#UUID_V2_INSECURE}; mutual TLS 1.3 with the pinned key either way. A device
 *   that fails the handshake is skipped. Never falls back to protocol 1.</li>
 *   <li><b>Legacy grace</b> (updated from a v1 build, never associated): protocol 1 on
 *   {@link BridgeTls#UUID_V1} as before, with the authorization fixes of {@link LinkPolicy}.</li>
 *   <li><b>Unassociated</b> (fresh install or revoked): no dialing at all until the installer
 *   associates a phone.</li>
 * </ul>
 */
public final class RfcommLink {

    /** Legacy (protocol 1) service UUID; the phone listens on it only in legacy grace. */
    public static final UUID RFCOMM_UUID = BridgeTls.UUID_V1;

    private static volatile Thread worker;
    private static volatile boolean running;
    public static volatile String status = "stopped";
    /** True while the process is kept alive by the companion binding instead of BridgeService. */
    static volatile boolean companion;
    /** Live link facts for {@link LinkInfoProvider}. */
    static final LinkStatus LINK = new LinkStatus(LinkPolicy.ROLE_PHONE);

    private static final String PREFS = "link";
    private static final String K_PHONE_MAC = "phone_mac";

    private RfcommLink() {}

    public static synchronized void start(Context ctx) {
        if (running) return;
        running = true;
        final Context app = ctx.getApplicationContext();
        BridgeHub.get(app); // notification channels ready before the first frame
        worker = new Thread(new Runnable() {
            @Override public void run() { loop(app); }
        }, "bridge-rfcomm");
        worker.setDaemon(true);
        worker.start();
    }

    public static synchronized void stop() {
        running = false;
        Thread t = worker;
        if (t != null) t.interrupt();
        worker = null;
        status = "stopped";
    }

    private static void loop(Context ctx) {
        long backoff = 2000;
        while (running) {
            AssociationStore store = AndroidPrefs.store(ctx);
            AssociationStore.State state = store.state();
            if (state == AssociationStore.State.UNASSOCIATED) {
                // No phone to trust: nothing to dial (no wakeups) until the installer associates one.
                status = "not linked: waiting for setup";
                LINK.sessionDown();
                waitForChange();
                backoff = 2000;
                continue;
            }
            BluetoothAdapter adapter = null;
            try {
                BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
                adapter = bm == null ? null : bm.getAdapter();
            } catch (Exception e) {
                android.util.Log.w("SHMBridge", "rfcomm: no BT manager: " + e);
            }
            if (adapter == null || !adapter.isEnabled()) {
                status = "Bluetooth off";
                sleep(backoff);
                backoff = Math.min(backoff * 2, 30000);
                continue;
            }
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null || bonded.isEmpty()) {
                status = "no paired devices";
                sleep(backoff);
                backoff = Math.min(backoff * 2, 30000);
                continue;
            }
            boolean served = state == AssociationStore.State.ASSOCIATED
                    ? secureRound(ctx, adapter, ordered(ctx, bonded), store)
                    : legacyRound(ctx, adapter, bonded);
            if (served) {
                backoff = 2000;
            } else {
                status = "no server (retrying)";
                sleep(backoff);
                backoff = Math.min(backoff * 2, 30000);
            }
        }
    }

    /** Protocol 1 (legacy grace): insecure RFCOMM to every bonded device, as v1 did. */
    private static boolean legacyRound(Context ctx, BluetoothAdapter adapter, Set<BluetoothDevice> bonded) {
        for (BluetoothDevice dev : bonded) {
            if (!running) return true;
            try {
                status = "connecting " + safeName(dev) + " (legacy)";
                BluetoothSocket sock = dev.createInsecureRfcommSocketToServiceRecord(BridgeTls.UUID_V1);
                try { adapter.cancelDiscovery(); } catch (Exception ignored) {}
                sock.connect();
                status = "linked (" + safeName(dev) + ", legacy)";
                android.util.Log.i("SHMBridge", "rfcomm: ready with " + safeName(dev) + " (legacy, not secured)");
                return pipeSession(sock, sock.getInputStream(), sock.getOutputStream(), sock, dev, ctx,
                        1, LinkStatus.TRANSPORT_LEGACY);
            } catch (Exception e) {
                android.util.Log.i("SHMBridge", "rfcomm: " + safeName(dev) + ": " + e);
            }
        }
        return false;
    }

    /**
     * Protocol 2: secure RFCOMM (or the insecure-transport fallback) + mutual TLS with the pinned
     * phone key. Returns true once a session with the authenticated phone ran.
     */
    private static boolean secureRound(Context ctx, BluetoothAdapter adapter, List<BluetoothDevice> devices,
                                       AssociationStore store) {
        byte[] pin = store.peerSpki();
        int gen = store.gen();
        if (pin == null) return false;
        AndroidIdentity id;
        try {
            id = AndroidIdentity.get(LinkPolicy.ROLE_WATCH);
        } catch (Exception e) {
            android.util.Log.w("SHMBridge", "rfcomm: identity unavailable: " + e.getClass().getSimpleName());
            LINK.failed(LinkStatus.AUTH_HANDSHAKE_FAILED);
            return false;
        }
        for (BluetoothDevice dev : devices) {
            if (!running || store.gen() != gen) return true;  // stopped or re-associated: start over
            String name = safeName(dev);
            BluetoothSocket sock = null;
            String transport = LinkStatus.TRANSPORT_SECURE;
            try {
                status = "connecting " + name;
                try { adapter.cancelDiscovery(); } catch (Exception ignored) {}
                try {
                    sock = dev.createRfcommSocketToServiceRecord(BridgeTls.UUID_V2_SECURE);
                    sock.connect();
                } catch (Exception secureFailed) {
                    closeQuietly(sock);
                    sock = null;
                    // The bond may not carry a secure socket (no authenticated link key): TLS still
                    // authenticates the phone on the insecure transport.
                    transport = LinkStatus.TRANSPORT_INSECURE;
                    sock = dev.createInsecureRfcommSocketToServiceRecord(BridgeTls.UUID_V2_INSECURE);
                    sock.connect();
                }
            } catch (Exception e) {
                closeQuietly(sock);
                android.util.Log.i("SHMBridge", "rfcomm: " + name + ": no bridge service (" + e.getClass().getSimpleName() + ")");
                continue;
            }
            final BluetoothSocket s = sock;
            TlsChannel tls;
            try {
                SSLEngine engine = BridgeTls.engine(true, id.key, id.cert, pin);
                tls = new TlsChannel(engine, s.getInputStream(), s.getOutputStream(), s);
                tls.handshake(BridgeTls.HANDSHAKE_TIMEOUT_MS);
                BridgeTls.verify(engine, pin);
                if (store.gen() != gen) throw new java.io.IOException("association changed");
            } catch (Exception e) {
                closeQuietly(s);
                boolean mismatch = BridgeTls.isPeerMismatch(e);
                LINK.failed(mismatch ? LinkStatus.AUTH_PEER_MISMATCH : LinkStatus.AUTH_HANDSHAKE_FAILED);
                android.util.Log.i("SHMBridge", "rfcomm: " + name + ": TLS " + (mismatch ? "peer key mismatch" : "failed")
                        + " (" + e.getClass().getSimpleName() + ")");
                continue;
            }
            status = "linked (" + name + ", " + transport + ")";
            android.util.Log.i("SHMBridge", "rfcomm: TLS with " + name + " (" + transport + " RFCOMM)");
            if (pipeSession(s, tls.in(), tls.out(), tls, dev, ctx, 2, transport)) return true;
        }
        return false;
    }

    /** Known phone first (last authenticated address, then CDM associations), then the other bonded devices. */
    private static List<BluetoothDevice> ordered(Context ctx, Set<BluetoothDevice> bonded) {
        List<String> first = new ArrayList<>();
        String last = phoneMac(ctx);
        if (!last.isEmpty()) first.add(last.toUpperCase(Locale.ROOT));
        for (String m : CompanionLink.associatedMacs(ctx)) if (!first.contains(m)) first.add(m);
        List<BluetoothDevice> out = new ArrayList<>();
        for (String m : first) {
            for (BluetoothDevice d : bonded) {
                if (m.equalsIgnoreCase(d.getAddress()) && !out.contains(d)) out.add(d);
            }
        }
        for (BluetoothDevice d : bonded) if (!out.contains(d)) out.add(d);
        return out;
    }

    /**
     * Serves the session with {@link FrameMux}: {@code /__bridge__/*} frames go to
     * {@link BridgeHub}. Blocks until the session dies or desynchronizes.
     *
     * <p>Legacy (proto 1): the phone address is remembered at once, as v1 did. Secure (proto 2):
     * the link counts as authenticated, and the address is remembered, only when the phone's v2
     * hello arrives over TLS (in TLS 1.3 the client learns that the server accepted its key only from
     * the server's first data).</p>
     *
     * @return proto 1: true (there was a link, do not try other devices). Proto 2: true when the
     *         phone's hello arrived, false when the session ended before (e.g. the phone refused our key).
     */
    private static boolean pipeSession(final BluetoothSocket sock, InputStream in, OutputStream out,
                                       Closeable closer, final BluetoothDevice dev, final Context ctx,
                                       final int proto, final String transport) {
        final boolean[] authenticated = {false};
        try {
            final BridgeHub hub = BridgeHub.get(ctx);
            FrameMux.Listener events = new FrameMux.Listener() {
                @Override public void onSessionOpen(FrameMux mux) {
                    status = "linked, session open";
                    if (proto == 1) {
                        LINK.sessionUp(1, transport);
                        rememberPhone(ctx, dev);
                    }
                    hub.onSessionOpen(mux, proto);
                }
                @Override public void onBridgeFrame(FrameMux mux, String path, byte[] data) {
                    hub.onBridgeFrame(mux, path, data);
                    if (proto == 2 && !authenticated[0] && hub.policy.isReady()) {
                        authenticated[0] = true;
                        LINK.sessionUp(2, transport);
                        rememberPhone(ctx, dev);
                        android.util.Log.i("SHMBridge", "rfcomm: phone authenticated (" + transport + ")");
                    }
                }
                @Override public void onSessionClosed(FrameMux mux, String reason) {
                    hub.onSessionClosed(mux, reason);
                    LINK.sessionDown();
                    if (proto == 2 && !authenticated[0]) LINK.failed(LinkStatus.AUTH_HANDSHAKE_FAILED);
                }
            };
            FrameMux mux = new FrameMux(in, out, closer,
                    events, new FrameMux.Logger() {
                        @Override public void log(String msg) {
                            android.util.Log.i(BridgeHub.TAG, "mux: " + msg);
                        }
                    }).maxFrame(LinkPolicy.PRE_AUTH_MAX_FRAME);
            android.util.Log.i("SHMBridge", "rfcomm: session with FrameMux active");
            mux.run();
            return proto == 1 || authenticated[0];
        } catch (Throwable t) {
            android.util.Log.i("SHMBridge", "rfcomm: session: " + t);
            return proto == 1 || authenticated[0];
        } finally {
            closeQuietly(closer);
            closeQuietly(sock);
            status = "session closed";
        }
    }

    /** Bluetooth address of the device that served the last session, "" if none yet. */
    static String phoneMac(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_PHONE_MAC, "");
    }

    private static void rememberPhone(Context ctx, BluetoothDevice dev) {
        try {
            String mac = dev.getAddress();
            if (mac != null && !mac.equals(phoneMac(ctx))) {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(K_PHONE_MAC, mac).apply();
            }
        } catch (Exception e) {
            android.util.Log.w("SHMBridge", "rfcomm: phone address: " + e);
        }
    }

    /** The pinned phone changed (associate / revoke): the live session closes and the loop starts
     *  over in the new mode. */
    static void onAssociationChanged(Context ctx) {
        android.util.Log.i(BridgeHub.TAG, "association changed: restarting the link");
        BridgeHub.get(ctx).closeSession("association changed");
        synchronized (WAKE) { WAKE.notifyAll(); }  // cut a backoff sleep or the unassociated wait short
    }

    private static final Object WAKE = new Object();

    /** Backoff sleep; {@link #onAssociationChanged} ends it early. */
    private static void sleep(long ms) {
        try {
            synchronized (WAKE) { WAKE.wait(ms); }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Waits (no timer, no wakeups) until the association changes or the link stops. */
    private static void waitForChange() {
        try {
            synchronized (WAKE) { WAKE.wait(); }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The device's name for the status text: the remote device chooses it, so it is reduced to
     *  plain characters ({@link LinkStatus#deviceLabel}) before anything shows or logs it. */
    private static String safeName(BluetoothDevice d) {
        try { return LinkStatus.deviceLabel(d.getName()); } catch (SecurityException e) { return "?"; }
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) try { c.close(); } catch (Exception ignored) {}
    }
}
