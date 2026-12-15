package shminterop.shmbridge.phone;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

import java.io.IOException;
import java.net.Socket;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import shminterop.shmbridge.common.AssociationStore;
import shminterop.shmbridge.common.BridgeTls;
import shminterop.shmbridge.common.Hello;
import shminterop.shmbridge.common.LinkPolicy;
import shminterop.shmbridge.common.LinkStatus;
import shminterop.shmbridge.common.TestKeys;
import shminterop.shmbridge.common.TestKit;
import shminterop.shmbridge.common.TlsChannel;

/**
 * Phone-side session scenarios on the host: the phone's TLS server (as {@code RfcommServer} sets it
 * up, from the association store) plus its frame checks ({@link PhoneGate}) and the status it
 * reports ({@link LinkStatus}), against a watch client over loopback with software keys.
 */
public final class PhoneSessionTest {

    static TestKeys.Id PHONE, WATCH, OTHER;
    static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "phone-test");
        t.setDaemon(true);
        return t;
    });

    /** The phone's view of one incoming connection, as RfcommServer + CommsHub handle it. */
    static final class PhoneSide {
        final AssociationStore store = new AssociationStore(new AssociationStore.MemoryKV());
        final LinkStatus status = new LinkStatus(LinkPolicy.ROLE_WATCH);
        final LinkPolicy policy = new LinkPolicy(LinkPolicy.ROLE_PHONE);
        TlsChannel tls;

        PhoneSide(boolean upgraded) {
            store.initMode(upgraded);
            policy.setOwnCaps(Collections.singletonList("alarm"));  // phone default caps
        }

        /** Accepts one TLS connection with the pinned key; true when the watch was authenticated. */
        boolean accept(Socket s) throws Exception {
            byte[] pin = store.peerSpki();
            if (pin == null) throw new IllegalStateException("not associated: the phone does not listen");
            tls = new TlsChannel(BridgeTls.engine(false, PHONE.key, PHONE.cert, pin), s.getInputStream(), s.getOutputStream(), s);
            try {
                tls.handshake(BridgeTls.HANDSHAKE_TIMEOUT_MS);
                BridgeTls.verify(tls.engine(), pin);
                status.sessionUp(2, LinkStatus.TRANSPORT_SECURE);
                policy.reset();
                return true;
            } catch (Exception e) {
                tls.close();
                status.failed(BridgeTls.isPeerMismatch(e) ? LinkStatus.AUTH_PEER_MISMATCH : LinkStatus.AUTH_HANDSHAKE_FAILED);
                return false;
            }
        }

        String auth() { return status.auth(store.state()); }
    }

    /** Watch client: handshakes and returns the channel (or null when its handshake fails). */
    static Future<TlsChannel> watchClient(Socket s, TestKeys.Id id, byte[] pin) {
        return POOL.submit(() -> {
            TlsChannel c = new TlsChannel(BridgeTls.engine(true, id.key, id.cert, pin), s.getInputStream(), s.getOutputStream(), s);
            try {
                c.handshake(BridgeTls.HANDSHAKE_TIMEOUT_MS);
                return c;
            } catch (IOException e) {
                c.close();
                return null;
            }
        });
    }

    static Hello watchHello(int v, String... caps) { return Hello.of(v, "watch", 19, 0, Arrays.asList(caps)); }

    static void authorizedWatch() throws Exception {
        PhoneSide p = new PhoneSide(false);
        eq("unassociated", p.auth(), "fresh install");
        p.store.associate(WATCH.spki, PHONE.spki);
        eq("associated", p.auth(), "pinned, waiting for the watch");
        Socket[] sp = TestKeys.pair();
        Future<TlsChannel> w = watchClient(sp[1], WATCH, PHONE.spki);
        check(p.accept(sp[0]), "authorized watch accepted");
        check(w.get(30, TimeUnit.SECONDS) != null, "watch side up");
        eq("ok", p.auth(), "auth ok");
        eq(null, PhoneGate.acceptHello(p.policy, p.status, watchHello(2, "notif", "alarm", "call"), 2), "v2 hello");
        eq(19, p.status.peerApp(), "peer app reported");
        eq(null, PhoneGate.admit(p.policy, "alarm/dismiss", "a1", true, true, false), "alarm op on a ringing alarm");
        p.tls.close();
    }

    static void unknownDeviceRefused() throws Exception {
        PhoneSide p = new PhoneSide(false);
        p.store.associate(WATCH.spki, PHONE.spki);
        Socket[] sp = TestKeys.pair();
        watchClient(sp[1], OTHER, PHONE.spki);
        check(!p.accept(sp[0]), "unpinned key refused");
        eq("peer_mismatch", p.auth(), "reported as peer_mismatch");
    }

    static void framesBeforeHelloAndWrongHello() throws Exception {
        PhoneSide p = new PhoneSide(false);
        p.store.associate(WATCH.spki, PHONE.spki);
        Socket[] sp = TestKeys.pair();
        Future<TlsChannel> w = watchClient(sp[1], WATCH, PHONE.spki);
        check(p.accept(sp[0]), "session up");
        w.get(30, TimeUnit.SECONDS);
        // Authenticated transport but no hello yet: nothing is acted on.
        eq("DROP_NOT_READY", PhoneGate.admit(p.policy, "alarm/dismiss", "a1", true, true, false), "before hello");
        eq(Boolean.FALSE, p.policy.isReady(), "not ready");
        // A v1 hello inside TLS: refused (and the hub then drops the session: no downgrade).
        check(PhoneGate.acceptHello(p.policy, p.status, watchHello(1, "alarm"), 2) != null, "v1 hello on v2 refused");
        check(PhoneGate.acceptHello(p.policy, p.status, Hello.of(2, "phone", 1, 0, null), 2) != null, "reflected role refused");
        check(PhoneGate.acceptHello(p.policy, p.status, null, 2) != null, "invalid JSON refused");
        eq(Boolean.FALSE, p.policy.isReady(), "still not ready");
        p.tls.close();
    }

    static void disabledCapsAndOperations() throws Exception {
        PhoneSide p = new PhoneSide(false);
        p.store.associate(WATCH.spki, PHONE.spki);
        eq(null, PhoneGate.acceptHello(p.policy, p.status, watchHello(2, "notif", "alarm", "call"), 2), "hello");
        // Phone caps = alarm only: notification and call operations are refused even from the pinned watch.
        eq("DROP_CAP", PhoneGate.admit(p.policy, "notif/reply", "n1", true, false, false), "notif off");
        eq("DROP_CAP", PhoneGate.admit(p.policy, "call/answer", "", false, false, true), "call off");
        eq(LinkPolicy.Verdict.DROP_CAP, p.policy.outgoing("notif/post"), "nothing mirrored out");
        // Everything on: the operation checks still apply.
        p.policy.setOwnCaps(Arrays.asList("notif", "alarm", "call"));
        check(PhoneGate.admit(p.policy, "notif/reply", "n1", false, false, false) != null, "unmirrored id refused");
        check(PhoneGate.admit(p.policy, "call/reject", "", false, false, false) != null, "no ringing call: refused");
        eq(null, PhoneGate.admit(p.policy, "call/reject", "", false, false, true), "ringing: allowed");
        eq("DROP_UNKNOWN", PhoneGate.admit(p.policy, "notif/post", "n1", true, false, false), "wrong direction");
        eq("DROP_UNKNOWN", PhoneGate.admit(p.policy, "admin/exec", "", true, true, true), "invalid path");
    }

    static void reconnectAfterMismatchAndRevocation() throws Exception {
        PhoneSide p = new PhoneSide(false);
        p.store.associate(WATCH.spki, PHONE.spki);
        Socket[] a = TestKeys.pair();
        watchClient(a[1], OTHER, PHONE.spki);
        check(!p.accept(a[0]), "impostor first");
        eq("peer_mismatch", p.auth(), "mismatch");
        Socket[] b = TestKeys.pair();
        Future<TlsChannel> w = watchClient(b[1], WATCH, PHONE.spki);
        check(p.accept(b[0]), "the real watch reconnects");
        w.get(30, TimeUnit.SECONDS);
        eq("ok", p.auth(), "failure cleared by the authenticated session");
        p.tls.close();
        p.status.sessionDown();
        // Revoke: the watch key is rejected immediately (no pin, the phone does not even listen).
        p.store.revoke();
        p.status.associationChanged();
        eq("unassociated", p.auth(), "revoked");
        TestKit.expect(IllegalStateException.class, () -> p.accept(TestKeys.pair()[0]), "no listener without a pin");
    }

    static void incompatibleVersions() throws Exception {
        // Upgraded phone, never associated (legacy grace) with a v1 watch: works as v1, reports "update watch".
        PhoneSide g = new PhoneSide(true);
        eq("legacy", g.auth(), "legacy grace");
        g.status.sessionUp(1, LinkStatus.TRANSPORT_LEGACY);
        eq(null, PhoneGate.acceptHello(g.policy, g.status, Hello.of(1, "watch", -1, 0, Arrays.asList("alarm")), 1), "v1 hello on the legacy link");
        eq("watch", g.status.update(), "update the watch bridge");
        // Associated phone and a v1 watch: the watch speaks plain frames, the TLS server refuses them;
        // the phone reports the failed handshake (and the patcher sees the watch's missing proto column).
        PhoneSide p = new PhoneSide(true);
        p.store.associate(WATCH.spki, PHONE.spki);
        Socket[] sp = TestKeys.pair();
        Future<Boolean> acc = POOL.submit(() -> p.accept(sp[0]));
        byte[] path = "/__bridge__/hello".getBytes();
        byte[] json = "{\"v\":1,\"role\":\"watch\",\"caps\":[\"alarm\"]}".getBytes();
        int len = 2 + path.length + json.length;
        sp[1].getOutputStream().write(new byte[] {0, 0, (byte) (len >>> 8), (byte) len, 0, (byte) path.length});
        sp[1].getOutputStream().write(path);
        sp[1].getOutputStream().write(json);
        check(!acc.get(30, TimeUnit.SECONDS), "v1 watch refused by the v2 server");
        eq("handshake_failed", p.auth(), "clear status: handshake_failed");
        eq(AssociationStore.State.ASSOCIATED, p.store.state(), "no fallback to legacy");
        sp[1].close();
    }

    public static void main(String[] args) throws Exception {
        PHONE = TestKeys.make("phone");
        WATCH = TestKeys.make("watch");
        OTHER = TestKeys.make("other");
        TestKit k = new TestKit("PhoneSessionTest");
        k.run("authorized watch: TLS, hello v2, auth ok", PhoneSessionTest::authorizedWatch);
        k.run("unknown device (unpinned key) refused", PhoneSessionTest::unknownDeviceRefused);
        k.run("unauthenticated session: frames before hello and wrong hellos refused", PhoneSessionTest::framesBeforeHelloAndWrongHello);
        k.run("disabled caps and operation checks", PhoneSessionTest::disabledCapsAndOperations);
        k.run("reconnect after a mismatch; revocation", PhoneSessionTest::reconnectAfterMismatchAndRevocation);
        k.run("incompatible versions: legacy update notice, v1 watch vs associated phone", PhoneSessionTest::incompatibleVersions);
        System.exit(k.finish());
    }
}
