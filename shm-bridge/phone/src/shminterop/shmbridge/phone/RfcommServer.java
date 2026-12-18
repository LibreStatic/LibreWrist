package shminterop.shmbridge.phone;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;

import javax.net.ssl.SSLEngine;

import shminterop.shmbridge.common.AndroidIdentity;
import shminterop.shmbridge.common.AndroidPrefs;
import shminterop.shmbridge.common.AssociationStore;
import shminterop.shmbridge.common.BridgeTls;
import shminterop.shmbridge.common.LinkPolicy;
import shminterop.shmbridge.common.LinkStatus;
import shminterop.shmbridge.common.PeerKeys;
import shminterop.shmbridge.common.TlsChannel;

/**
 * The phone's RFCOMM server; what it listens on depends on the association
 * ({@link AssociationStore}):
 *
 * <ul>
 *   <li><b>Associated</b>: protocol 2 only, on {@link BridgeTls#UUID_V2_SECURE} (secure RFCOMM,
 *   preferred) and {@link BridgeTls#UUID_V2_INSECURE} (insecure RFCOMM, for bonds that cannot carry
 *   a secure socket). Either way the connection must pass mutual TLS 1.3 with the pinned watch key
 *   before any frame is read. The legacy service is never offered again.</li>
 *   <li><b>Legacy grace</b>: protocol 1 on {@link BridgeTls#UUID_V1}, insecure RFCOMM, no TLS (only
 *   for installs updated from v1 that were never associated).</li>
 *   <li><b>Unassociated</b>: does not listen at all; {@link #open} waits for an association.</li>
 * </ul>
 *
 * <p>Every mode refuses peers that are not bonded (e.g. an auto-accepted temporary pairing). One
 * connection at a time: the listeners are closed while a session is served, as before.</p>
 */
final class RfcommServer implements BridgeLink.Transport {

    static final String TAG = BridgeLink.TAG;

    private final Context ctx;
    private final Object lock = new Object();
    /** Bumped by {@link #abort}; an open() that sees it move gives up. */
    private int abortSeq;
    private final List<BluetoothServerSocket> servers = new ArrayList<>();

    RfcommServer(Context ctx) { this.ctx = ctx; }

    @Override public String describe() { return "bt rfcomm"; }

    @Override public void abort() {
        synchronized (lock) {
            abortSeq++;
            for (BluetoothServerSocket s : servers) {
                try { s.close(); } catch (IOException ignored) {}
            }
            servers.clear();
            lock.notifyAll();
        }
    }

    @Override public BridgeLink.Conn open() throws IOException {
        int seq;
        synchronized (lock) { seq = abortSeq; }
        AssociationStore store = AndroidPrefs.store(ctx);
        AssociationStore.State state = store.state();
        if (state == AssociationStore.State.UNASSOCIATED) {
            // Nothing to trust: no listener, no wakeups, until an association (or stop) aborts.
            Log.i(TAG, "link: not associated with a watch: not listening");
            synchronized (lock) {
                while (seq == abortSeq) {
                    try { lock.wait(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
            }
            throw new IOException("association changed");
        }
        BluetoothManager bm = ctx.getSystemService(BluetoothManager.class);
        BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
        if (ad == null || !ad.isEnabled()) throw new IOException("Bluetooth off");
        if (state == AssociationStore.State.LEGACY_GRACE) {
            Accepted a = accept(ad, seq, new UUID[] {BridgeTls.UUID_V1}, new boolean[] {false},
                    new String[] {LinkStatus.TRANSPORT_LEGACY});
            requireBonded(a.socket);
            Log.i(TAG, "link: legacy connection (not secured; waiting for the patcher to link both bridges)");
            return plain(a.socket);
        }
        byte[] pin = store.peerSpki();
        int gen = store.gen();
        if (pin == null) throw new IOException("association changed");
        AndroidIdentity id;
        try {
            id = AndroidIdentity.get(LinkPolicy.ROLE_PHONE);
        } catch (Exception e) {
            CommsHub.LINK.failed(LinkStatus.AUTH_HANDSHAKE_FAILED);
            throw new IOException("identity unavailable: " + e.getClass().getSimpleName());
        }
        Accepted a = accept(ad, seq,
                new UUID[] {BridgeTls.UUID_V2_SECURE, BridgeTls.UUID_V2_INSECURE},
                new boolean[] {true, false},
                new String[] {LinkStatus.TRANSPORT_SECURE, LinkStatus.TRANSPORT_INSECURE});
        requireBonded(a.socket);
        final BluetoothSocket s = a.socket;
        try {
            SSLEngine engine = BridgeTls.engine(false, id.key, id.cert, pin);
            final TlsChannel tls = new TlsChannel(engine, s.getInputStream(), s.getOutputStream(), s);
            tls.handshake(BridgeTls.HANDSHAKE_TIMEOUT_MS);
            BridgeTls.verify(engine, pin);
            if (store.gen() != gen) throw new IOException("association changed during the handshake");
            Log.i(TAG, "link: watch authenticated (" + a.transport + " RFCOMM, key " + PeerKeys.shortFp(PeerKeys.fingerprint(pin)) + ")");
            final String who = name(s);
            final String addr = address(s);
            final String transport = a.transport;
            return new BridgeLink.Conn() {
                @Override public String peerAddress() { return addr; }
                @Override public InputStream in() { return tls.in(); }
                @Override public OutputStream out() { return tls.out(); }
                @Override public void close() { tls.close(); }
                @Override public String describe() { return "TLS/RFCOMM " + who + " (" + transport + ")"; }
                @Override public int proto() { return 2; }
                @Override public String transport() { return transport; }
            };
        } catch (Exception e) {
            try { s.close(); } catch (IOException ignored) {}
            boolean mismatch = BridgeTls.isPeerMismatch(e);
            CommsHub.LINK.failed(mismatch ? LinkStatus.AUTH_PEER_MISMATCH : LinkStatus.AUTH_HANDSHAKE_FAILED);
            throw new IOException("TLS " + (mismatch ? "peer key mismatch" : "failed") + " (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static final class Accepted {
        final BluetoothSocket socket;
        final String transport;

        Accepted(BluetoothSocket socket, String transport) {
            this.socket = socket;
            this.transport = transport;
        }
    }

    /**
     * Listens on every given UUID at once and returns the first accepted connection; all listeners
     * are closed before returning (a connection accepted late is closed). A listener that cannot
     * be opened is skipped while another one works.
     */
    private Accepted accept(BluetoothAdapter ad, int seq, UUID[] uuids, boolean[] secure, String[] transports)
            throws IOException {
        final List<BluetoothServerSocket> open = new ArrayList<>();
        final String[] openTransport = new String[uuids.length];
        IOException firstError = null;
        for (int i = 0; i < uuids.length; i++) {
            try {
                BluetoothServerSocket ss = secure[i]
                        ? ad.listenUsingRfcommWithServiceRecord("SHMBridgeComms", uuids[i])
                        : ad.listenUsingInsecureRfcommWithServiceRecord("SHMBridgeComms", uuids[i]);
                openTransport[open.size()] = transports[i];
                open.add(ss);
            } catch (SecurityException e) {
                closeAll(open);
                throw new IOException("missing BLUETOOTH_CONNECT", e);
            } catch (IOException e) {
                Log.w(TAG, "link: " + transports[i] + " listener unavailable (" + e.getMessage() + ")");
                if (firstError == null) firstError = e;
            }
        }
        if (open.isEmpty()) throw firstError != null ? firstError : new IOException("no listener");
        synchronized (lock) {
            if (seq != abortSeq) {
                closeAll(open);
                throw new IOException("aborted");
            }
            servers.addAll(open);
        }
        Log.i(TAG, "link: RFCOMM listening (" + String.join(", ", java.util.Arrays.copyOf(openTransport, open.size())) + ")");
        try {
            if (open.size() == 1) return new Accepted(open.get(0).accept(), openTransport[0]);
            final LinkedBlockingQueue<Object[]> q = new LinkedBlockingQueue<>();
            final boolean[] done = {false};
            for (int i = 0; i < open.size(); i++) {
                final BluetoothServerSocket ss = open.get(i);
                final String t = openTransport[i];
                Thread th = new Thread(() -> {
                    try {
                        BluetoothSocket s = ss.accept();
                        synchronized (done) {
                            if (done[0]) { try { s.close(); } catch (IOException ignored) {} return; }
                            q.offer(new Object[] {s, t});
                        }
                    } catch (IOException e) {
                        q.offer(new Object[] {e, t});
                    }
                }, "bridge-comms-accept-" + t);
                th.setDaemon(true);
                th.start();
            }
            IOException last = null;
            for (int got = 0; got < open.size(); got++) {
                Object[] r;
                try {
                    r = q.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
                if (r[0] instanceof BluetoothSocket) {
                    synchronized (done) {
                        done[0] = true;
                        // A second connection accepted at the same moment is not served.
                        for (Object[] extra : q) {
                            if (extra[0] instanceof BluetoothSocket) {
                                try { ((BluetoothSocket) extra[0]).close(); } catch (IOException ignored) {}
                            }
                        }
                        q.clear();
                    }
                    return new Accepted((BluetoothSocket) r[0], (String) r[1]);
                }
                last = (IOException) r[0];
            }
            throw last != null ? last : new IOException("no connection");
        } finally {
            synchronized (lock) {
                servers.removeAll(open);
            }
            closeAll(open);
        }
    }

    private static void closeAll(List<BluetoothServerSocket> l) {
        for (BluetoothServerSocket s : l) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    /** Temporary (unbonded) peers, e.g. an auto-accepted Just Works pairing, are refused before
     *  they can send anything. */
    private static void requireBonded(BluetoothSocket s) throws IOException {
        boolean bonded;
        try { bonded = s.getRemoteDevice().getBondState() == BluetoothDevice.BOND_BONDED; }
        catch (SecurityException e) { bonded = false; }
        if (!bonded) {
            try { s.close(); } catch (IOException ignored) {}
            throw new IOException("peer not bonded: refused");
        }
    }

    private static String address(BluetoothSocket s) {
        try { return s.getRemoteDevice().getAddress(); } catch (SecurityException e) { return null; }
    }

    private static String name(BluetoothSocket s) {
        try { return String.valueOf(s.getRemoteDevice().getName()); } catch (SecurityException e) { return "?"; }
    }

    private static BridgeLink.Conn plain(final BluetoothSocket s) {
        final String who = name(s);
        final String addr = address(s);
        return new BridgeLink.Conn() {
            @Override public String peerAddress() { return addr; }
            @Override public InputStream in() throws IOException { return s.getInputStream(); }
            @Override public OutputStream out() throws IOException { return s.getOutputStream(); }
            @Override public void close() throws IOException { s.close(); }
            @Override public String describe() { return "RFCOMM " + who + " (legacy)"; }
            @Override public int proto() { return 1; }
            @Override public String transport() { return LinkStatus.TRANSPORT_LEGACY; }
        };
    }
}
