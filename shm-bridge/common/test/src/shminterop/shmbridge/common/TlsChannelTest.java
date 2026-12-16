package shminterop.shmbridge.common;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.Socket;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;

/**
 * Two-peer TLS loopback tests of {@link BridgeTls} + {@link TlsChannel} with software keys on the
 * host (made with keytool, P-256, in {@code test.work}). The "phone" is the TLS server, the
 * "watch" the client, as on the devices.
 */
public final class TlsChannelTest {

    static final class Id {
        final java.security.PrivateKey key;
        final X509Certificate cert;
        final byte[] spki;

        Id(TestKeys.Id t) {
            this.key = t.key;
            this.cert = t.cert;
            this.spki = t.spki;
        }
    }

    static Id PHONE, WATCH, INTRUDER;
    static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "tls-test");
        t.setDaemon(true);
        return t;
    });

    static Id makeKey(String name) throws Exception { return new Id(TestKeys.make(name)); }

    static Socket[] pair() throws IOException { return TestKeys.pair(); }

    static TlsChannel channel(Socket s, SSLEngine e) throws IOException {
        return new TlsChannel(e, s.getInputStream(), s.getOutputStream(), s);
    }

    /** Result of one handshake attempt on each side. */
    static final class Outcome {
        TlsChannel phone, watch;
        Throwable phoneErr, watchErr;
    }

    static Outcome connect(Id phoneId, byte[] phonePin, Id watchId, byte[] watchPin) throws Exception {
        Socket[] sp = pair();
        final TlsChannel ph = channel(sp[0], BridgeTls.engine(false, phoneId.key, phoneId.cert, phonePin));
        final TlsChannel wa = channel(sp[1], BridgeTls.engine(true, watchId.key, watchId.cert, watchPin));
        Future<Throwable> fp = POOL.submit(hs(ph, phonePin));
        Future<Throwable> fw = POOL.submit(hs(wa, watchPin));
        Outcome o = new Outcome();
        o.phoneErr = fp.get(30, TimeUnit.SECONDS);
        o.watchErr = fw.get(30, TimeUnit.SECONDS);
        o.phone = ph;
        o.watch = wa;
        return o;
    }

    static Callable<Throwable> hs(final TlsChannel c, final byte[] pin) {
        return () -> {
            try {
                c.handshake(BridgeTls.HANDSHAKE_TIMEOUT_MS);
                BridgeTls.verify(c.engine(), pin);
                return null;
            } catch (Throwable t) {
                c.close();
                return t;
            }
        };
    }

    static void mutualAuthAndData() throws Exception {
        Outcome o = connect(PHONE, WATCH.spki, WATCH, PHONE.spki);
        try {
            eq(null, o.phoneErr, "phone handshake");
            eq(null, o.watchErr, "watch handshake");
            eq(BridgeTls.ALPN, o.phone.engine().getApplicationProtocol(), "ALPN");
            eq("TLSv1.3", o.watch.engine().getSession().getProtocol(), "TLS 1.3");
            // Frames both ways, one larger than a TLS record (16 KB), through FrameMux framing.
            byte[] big = new byte[60 * 1024];
            new Random(7).nextBytes(big);
            Future<byte[]> got = POOL.submit(() -> readN(o.phone.in(), big.length + 4));
            OutputStream wo = o.watch.out();
            wo.write(new byte[] {0, 0, (byte) (big.length >>> 8), (byte) big.length});
            wo.write(big);
            byte[] r = got.get(10, TimeUnit.SECONDS);
            check(Arrays.equals(big, Arrays.copyOfRange(r, 4, r.length)), "60 KB intact");
            o.phone.out().write("pong".getBytes());
            eq("pong", new String(readN(o.watch.in(), 4)), "reverse direction");
        } finally {
            o.phone.close();
            o.watch.close();
        }
    }

    static void concurrentWriters() throws Exception {
        Outcome o = connect(PHONE, WATCH.spki, WATCH, PHONE.spki);
        try {
            eq(null, o.phoneErr, "handshake");
            final int writers = 4, each = 200, size = 3000;
            Future<byte[]> got = POOL.submit(() -> readN(o.phone.in(), writers * each * size));
            Future<?>[] fs = new Future<?>[writers];
            for (int w = 0; w < writers; w++) {
                final byte tag = (byte) w;
                fs[w] = POOL.submit(() -> {
                    byte[] chunk = new byte[size];
                    Arrays.fill(chunk, tag);
                    for (int i = 0; i < each; i++) o.watch.out().write(chunk);
                    return null;
                });
            }
            for (Future<?> f : fs) f.get(20, TimeUnit.SECONDS);
            byte[] all = got.get(20, TimeUnit.SECONDS);
            // Every write is atomic: each 3000-byte chunk is one tag.
            for (int c = 0; c < all.length; c += size) {
                for (int i = 1; i < size; i++) {
                    if (all[c + i] != all[c]) throw new AssertionError("interleaved write at " + (c + i));
                }
            }
        } finally {
            o.phone.close();
            o.watch.close();
        }
    }

    static void unknownWatchRefused() throws Exception {
        // An intruder (any other key) dials the phone: the phone refuses it during the handshake.
        Outcome o = connect(PHONE, WATCH.spki, INTRUDER, PHONE.spki);
        try {
            check(o.phoneErr != null, "phone refuses the unpinned key");
            check(BridgeTls.isPeerMismatch(o.phoneErr), "reported as peer mismatch: " + o.phoneErr);
            // TLS 1.3: the client may finish before the server's verdict; its first read then fails.
            if (o.watchErr == null) {
                try {
                    int n = o.watch.in().read(new byte[1]);
                    check(n < 0, "no data for the intruder");
                } catch (IOException expected) {
                    // alert
                }
            }
        } finally {
            o.phone.close();
            o.watch.close();
        }
    }

    static void impostorPhoneRefused() throws Exception {
        // An impostor phone (another key) answers the watch: the watch refuses it.
        Outcome o = connect(INTRUDER, WATCH.spki, WATCH, PHONE.spki);
        try {
            check(o.watchErr != null, "watch refuses the impostor");
            check(BridgeTls.isPeerMismatch(o.watchErr), "peer mismatch: " + o.watchErr);
            check(o.phoneErr != null, "impostor gets no session");
        } finally {
            o.phone.close();
            o.watch.close();
        }
    }

    static void wrongAlpnRefused() throws Exception {
        Socket[] sp = pair();
        TlsChannel ph = channel(sp[0], BridgeTls.engine(false, PHONE.key, PHONE.cert, WATCH.spki));
        SSLEngine we = BridgeTls.engine(true, WATCH.key, WATCH.cert, PHONE.spki);
        SSLParameters p = we.getSSLParameters();
        p.setApplicationProtocols(new String[] {"shmbridge/3"});
        we.setSSLParameters(p);
        TlsChannel wa = channel(sp[1], we);
        Future<Throwable> fp = POOL.submit(hs(ph, WATCH.spki));
        Future<Throwable> fw = POOL.submit(hs(wa, PHONE.spki));
        Throwable a = fp.get(30, TimeUnit.SECONDS), b = fw.get(30, TimeUnit.SECONDS);
        check(a != null || b != null, "a different protocol version never links");
        check(a != null, "phone refuses: " + a);
        ph.close();
        wa.close();
    }

    static void legacyBytesToSecureServer() throws Exception {
        // A v1 watch speaks plain frames on a v2 service: the handshake fails and no frame is read.
        Socket[] sp = pair();
        TlsChannel ph = channel(sp[0], BridgeTls.engine(false, PHONE.key, PHONE.cert, WATCH.spki));
        Future<Throwable> fp = POOL.submit(hs(ph, WATCH.spki));
        OutputStream raw = sp[1].getOutputStream();
        byte[] hello = "{\"v\":1,\"role\":\"watch\",\"caps\":[\"notif\"]}".getBytes();
        String path = "/__bridge__/hello";
        int len = 2 + path.length() + hello.length;
        try {
            raw.write(new byte[] {0, 0, (byte) (len >>> 8), (byte) len, 0, (byte) path.length()});
            raw.write(path.getBytes());
            raw.write(hello);
            raw.flush();
        } catch (java.io.IOException refusedFirst) {
            // The server may refuse the first bytes and close before the rest is written (Broken pipe): that is
            // the refusal this test expects, checked below.
        }
        Throwable t = fp.get(30, TimeUnit.SECONDS);
        check(t != null, "handshake refused the legacy bytes");
        check(!(t instanceof InterruptedIOException), "refused at once, not by the timeout: " + t);
        sp[1].close();
    }

    static void handshakeTimeout() throws Exception {
        Socket[] sp = pair();
        sp[0].setSoTimeout(0);  // like RFCOMM: no read timeout, only the watchdog
        TlsChannel ph = channel(sp[0], BridgeTls.engine(false, PHONE.key, PHONE.cert, WATCH.spki));
        long t0 = System.currentTimeMillis();
        try {
            ph.handshake(500);
            throw new AssertionError("a silent peer must not complete");
        } catch (InterruptedIOException expected) {
            long dt = System.currentTimeMillis() - t0;
            check(dt >= 400 && dt < 5000, "cut by the watchdog after ~500 ms (" + dt + ")");
        }
        check(sp[0].isClosed(), "raw socket closed");
        sp[1].close();
    }

    static void closeNotifyEndsPeerStream() throws Exception {
        Outcome o = connect(PHONE, WATCH.spki, WATCH, PHONE.spki);
        eq(null, o.phoneErr, "handshake");
        o.watch.close();
        eq(-1, o.phone.in().read(new byte[8]), "peer sees a clean end");
        o.phone.close();
    }

    static void frameMuxStyleOverTls() throws Exception {
        // The FrameMux codec over TLS: frames delivered intact, and the session's frame limit
        // still applies inside TLS (pre-hello frames are small).
        Outcome o = connect(PHONE, WATCH.spki, WATCH, PHONE.spki);
        try {
            eq(null, o.phoneErr, "handshake");
            String path = "/__bridge__/notif/post";
            byte[] data = new byte[20000];
            int len = 2 + path.length() + data.length;
            byte[] frame = new byte[4 + len];
            frame[0] = (byte) (len >>> 24); frame[1] = (byte) (len >>> 16);
            frame[2] = (byte) (len >>> 8); frame[3] = (byte) len;
            frame[4] = 0; frame[5] = (byte) path.length();
            System.arraycopy(path.getBytes(), 0, frame, 6, path.length());
            o.watch.out().write(frame);
            DataInputStream in = new DataInputStream(o.phone.in());
            int got = in.readInt();
            eq(len, got, "len");
            check(got > LinkPolicy.PRE_AUTH_MAX_FRAME, "this frame is over the pre-hello limit (the link closes on it)");
            check(got < LinkPolicy.MAX_FRAME, "and under the session limit");
            byte[] rest = new byte[got];
            in.readFully(rest);
            eq(path, new String(rest, 2, path.length()), "path");
        } finally {
            o.phone.close();
            o.watch.close();
        }
    }

    static void reconnectAndRevocation() throws Exception {
        // Two sessions in a row: each with its own context (no resumption), both authenticated.
        for (int i = 0; i < 2; i++) {
            Outcome o = connect(PHONE, WATCH.spki, WATCH, PHONE.spki);
            eq(null, o.phoneErr, "session " + i);
            eq(null, o.watchErr, "session " + i);
            o.phone.close();
            o.watch.close();
        }
        // The phone re-links to a new watch: the old watch key is rejected at the next handshake.
        AssociationStore store = new AssociationStore(new AssociationStore.MemoryKV());
        store.initMode(false);
        store.associate(WATCH.spki, PHONE.spki);
        Outcome ok = connect(PHONE, store.peerSpki(), WATCH, PHONE.spki);
        eq(null, ok.phoneErr, "pinned watch accepted");
        ok.phone.close();
        ok.watch.close();
        store.associate(INTRUDER.spki, PHONE.spki);  // stands in for "the new watch"
        Outcome old = connect(PHONE, store.peerSpki(), WATCH, PHONE.spki);
        check(old.phoneErr != null && BridgeTls.isPeerMismatch(old.phoneErr), "replaced key rejected");
        old.phone.close();
        old.watch.close();
        // Revoked: there is no pin, so no engine (the bridge does not even listen).
        store.revoke();
        check(store.peerSpki() == null, "no pin after revoke");
        TestKit.expect(IllegalArgumentException.class,
                () -> BridgeTls.engine(false, PHONE.key, PHONE.cert, store.peerSpki()), "no engine without a pin");
    }

    static byte[] readN(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new IOException("EOF after " + off);
            off += r;
        }
        return b;
    }

    public static void main(String[] args) throws Exception {
        PHONE = makeKey("phone");
        WATCH = makeKey("watch");
        INTRUDER = makeKey("intruder");
        TestKit k = new TestKit("TlsChannelTest");
        k.run("pinned mutual TLS 1.3, ALPN, data both ways (> 16 KB)", TlsChannelTest::mutualAuthAndData);
        k.run("concurrent writers keep writes whole", TlsChannelTest::concurrentWriters);
        k.run("unknown device (unpinned key) refused by the phone", TlsChannelTest::unknownWatchRefused);
        k.run("wrong identity: impostor phone refused by the watch", TlsChannelTest::impostorPhoneRefused);
        k.run("different ALPN (protocol version) refused", TlsChannelTest::wrongAlpnRefused);
        k.run("v1 bytes to a v2 server: handshake fails", TlsChannelTest::legacyBytesToSecureServer);
        k.run("handshake timeout", TlsChannelTest::handshakeTimeout);
        k.run("close_notify ends the peer's stream", TlsChannelTest::closeNotifyEndsPeerStream);
        k.run("frames over TLS keep the framing and limits", TlsChannelTest::frameMuxStyleOverTls);
        k.run("reconnect, re-link and revocation", TlsChannelTest::reconnectAndRevocation);
        System.exit(k.finish());
    }
}
