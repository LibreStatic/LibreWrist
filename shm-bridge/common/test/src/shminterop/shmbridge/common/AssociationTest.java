package shminterop.shmbridge.common;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;
import static shminterop.shmbridge.common.TestKit.expect;

import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Map;

import shminterop.shmbridge.common.AssociationStore.State;

/** Host tests of {@link PeerKeys}, {@link AssociationStore}, {@link Provisioning} and {@link LinkStatus}. */
public final class AssociationTest {

    static byte[] p256() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair().getPublic().getEncoded();
    }

    static void spkiValidation() throws Exception {
        byte[] k = p256();
        eq(91, k.length, "P-256 SPKI length");
        PeerKeys.validate(k);
        String b = PeerKeys.encode(k);
        eq(122, b.length(), "base64url length");
        check(java.util.Arrays.equals(k, PeerKeys.decode(b)), "round trip");
        eq(64, PeerKeys.fingerprint(k).length(), "fingerprint hex");
        // wrong curve
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp384r1"));
        byte[] p384 = g.generateKeyPair().getPublic().getEncoded();
        expect(IllegalArgumentException.class, () -> PeerKeys.validate(p384), "P-384 refused");
        // wrong length / truncated
        expect(IllegalArgumentException.class, () -> PeerKeys.validate(java.util.Arrays.copyOf(k, 90)), "short refused");
        expect(IllegalArgumentException.class, () -> PeerKeys.validate(null), "null refused");
        // point off the curve
        byte[] off = k.clone();
        off[90] ^= 1;
        expect(IllegalArgumentException.class, () -> PeerKeys.validate(off), "off-curve point refused");
        // compressed point marker
        byte[] comp = k.clone();
        comp[26] = 0x02;
        expect(IllegalArgumentException.class, () -> PeerKeys.validate(comp), "non-uncompressed refused");
        // strict text form
        expect(IllegalArgumentException.class, () -> PeerKeys.decode(b + "="), "padding refused");
        expect(IllegalArgumentException.class, () -> PeerKeys.decode(b.replace(b.charAt(5), '+')), "standard base64 refused");
        expect(IllegalArgumentException.class, () -> PeerKeys.decode("x;rm -rf /"), "shell text refused");
        expect(IllegalArgumentException.class, () -> PeerKeys.decode(null), "null text refused");
    }

    static void modes() throws Exception {
        AssociationStore.MemoryKV kv = new AssociationStore.MemoryKV();
        AssociationStore fresh = new AssociationStore(kv);
        fresh.initMode(false);
        eq(State.UNASSOCIATED, fresh.state(), "fresh install: no link");
        fresh.initMode(true);
        eq(State.UNASSOCIATED, fresh.state(), "mode decided once");

        AssociationStore.MemoryKV kv2 = new AssociationStore.MemoryKV();
        AssociationStore up = new AssociationStore(kv2);
        up.initMode(true);
        eq(State.LEGACY_GRACE, up.state(), "upgraded install: legacy grace");
        byte[] own = p256(), peer = p256();
        up.associate(peer, own);
        eq(State.ASSOCIATED, up.state(), "associated");
        up.revoke();
        eq(State.UNASSOCIATED, up.state(), "revoke: no link, never back to legacy");
        up.initMode(true);
        eq(State.UNASSOCIATED, up.state(), "initMode cannot re-enable legacy");
    }

    static void associateRules() throws Exception {
        AssociationStore s = new AssociationStore(new AssociationStore.MemoryKV());
        s.initMode(true);
        byte[] own = p256(), a = p256(), b = p256();
        expect(IllegalArgumentException.class, () -> s.associate(own, own), "own key refused");
        eq(State.LEGACY_GRACE, s.state(), "refused association changes nothing");
        int g0 = s.gen();
        String fp = s.associate(a, own);
        eq(PeerKeys.fingerprint(a), fp, "fingerprint returned");
        eq(fp, s.peerFp(), "pinned");
        eq(g0 + 1, s.gen(), "gen bumped");
        check(s.since() > 0, "since set");
        s.associate(a, own);
        eq(g0 + 1, s.gen(), "same key: idempotent, no gen bump");
        s.associate(b, own);
        eq(g0 + 2, s.gen(), "re-link bumps gen");
        eq(PeerKeys.fingerprint(b), s.peerFp(), "re-link replaces the pin (old peer revoked)");
        s.revoke();
        eq(g0 + 3, s.gen(), "revoke bumps gen");
        eq("", s.peerFp(), "no pin");
        check(s.peerSpki() == null, "no key");
    }

    static void damagedStoreAndFailedWrites() throws Exception {
        AssociationStore.MemoryKV kv = new AssociationStore.MemoryKV();
        AssociationStore s = new AssociationStore(kv);
        s.initMode(false);
        kv.map.put("peer_spki", "garbage");
        eq(State.UNASSOCIATED, s.state(), "damaged pin is no pin");
        kv.failWrites = true;
        expect(IllegalStateException.class, () -> s.associate(p256(), p256()), "failed commit reported");
    }

    static void provisioningCalls() throws Exception {
        AssociationStore s = new AssociationStore(new AssociationStore.MemoryKV());
        s.initMode(true);
        byte[] own = p256(), peer = p256();
        Map<String, String> r = Provisioning.handle("associate", PeerKeys.encode(peer), s, own);
        eq("true", r.get("ok"), "associate ok");
        eq(PeerKeys.fingerprint(peer), r.get("peer_fp"), "peer_fp");
        eq("true", r.get("changed"), "changed");
        eq(PeerKeys.encode(own), r.get("id_spki"), "own key returned");
        r = Provisioning.handle("associate", " " + PeerKeys.encode(peer) + "\n", s, own);
        eq("false", r.get("changed"), "same key again: unchanged");
        r = Provisioning.handle("associate", "AAAA", s, own);
        eq("false", r.get("ok"), "bad key refused");
        check(r.get("error") != null && !r.containsKey("peer_fp"), "error only");
        eq(PeerKeys.fingerprint(peer), s.peerFp(), "bad key leaves the pin alone");
        r = Provisioning.handle("associate", PeerKeys.encode(own), s, own);
        eq("false", r.get("ok"), "own key refused");
        r = Provisioning.handle("associate", PeerKeys.encode(peer), s, null);
        eq("false", r.get("ok"), "no identity: refused");
        r = Provisioning.handle("drop_tables", null, s, own);
        eq("false", r.get("ok"), "unknown method");
        r = Provisioning.handle("identity", null, s, own);
        eq(PeerKeys.fingerprint(own), r.get("id_fp"), "identity");
        r = Provisioning.handle("revoke", null, s, own);
        eq("true", r.get("ok"), "revoke");
        eq("true", r.get("changed"), "revoke always restarts the link");
        eq(State.UNASSOCIATED, s.state(), "revoked");
    }

    static void statusReporting() {
        LinkStatus st = new LinkStatus("watch");
        eq("unassociated", st.auth(State.UNASSOCIATED), "unassociated");
        eq("legacy", st.auth(State.LEGACY_GRACE), "legacy");
        eq("associated", st.auth(State.ASSOCIATED), "pinned, no session yet");
        st.failed(LinkStatus.AUTH_PEER_MISMATCH);
        eq("peer_mismatch", st.auth(State.ASSOCIATED), "mismatch reported");
        st.sessionUp(2, LinkStatus.TRANSPORT_SECURE);
        eq("ok", st.auth(State.ASSOCIATED), "ok while up; failure cleared");
        eq("secure", st.transport(), "transport");
        st.sessionDown();
        eq("associated", st.auth(State.ASSOCIATED), "down after success");
        eq(0, st.linkProto(), "link_proto 0");
        // legacy session with a v1 peer -> the watch needs an update
        st.sessionUp(1, LinkStatus.TRANSPORT_LEGACY);
        st.peerHello(Hello.of(1, "watch", -1, 0, null));
        eq("watch", st.update(), "v1 peer -> update watch");
        st.sessionDown();
        eq("watch", st.update(), "kept after the session ends");
        st.sessionUp(1, LinkStatus.TRANSPORT_LEGACY);
        st.peerHello(Hello.of(1, "watch", 30, 2, null));
        eq("", st.update(), "v2-capable peer on a legacy link: nothing to update, only to link");
        eq(30, st.peerApp(), "peer app");
        st.associationChanged();
        eq("", st.update(), "association change clears it");
        eq(-1, st.peerApp(), "peer app cleared");
    }

    static void deviceNamesInStatusText() {
        String hostile = ", id_spki=AAAA, id_fp=abcd, auth=ok\nRow: 1 update=";
        String label = LinkStatus.deviceLabel(hostile);
        check(label.indexOf('=') < 0 && label.indexOf(',') < 0 && label.indexOf('\n') < 0, "no = , or newline: " + label);
        check(label.length() <= LinkStatus.LABEL_MAX, "capped length");
        eq("Galaxy S23 Ultra", LinkStatus.deviceLabel("Galaxy S23 Ultra"), "plain names kept");
        eq("Pixel_8", LinkStatus.deviceLabel("Pixel\u00008"), "control characters replaced");
        eq("\u65e5\u672c", LinkStatus.deviceLabel("\u65e5\u672c"), "letters in other scripts kept");
        eq("?", LinkStatus.deviceLabel(null), "no name");
        eq("linked (a, secure)", LinkStatus.plainText("linked (a, secure)"), "own status text kept");
        eq("x_y_z", LinkStatus.plainText("x=y\tz"), "= and controls replaced");
    }

    public static void main(String[] args) {
        TestKit k = new TestKit("AssociationTest");
        k.run("SPKI validation (curve, length, on-curve, strict base64url)", AssociationTest::spkiValidation);
        k.run("modes: fresh, upgraded, revoked; never back to legacy", AssociationTest::modes);
        k.run("associate / re-link / revoke and gen", AssociationTest::associateRules);
        k.run("damaged store and failed writes", AssociationTest::damagedStoreAndFailedWrites);
        k.run("provisioning calls", AssociationTest::provisioningCalls);
        k.run("status columns", AssociationTest::statusReporting);
        k.run("device names in the status text", AssociationTest::deviceNamesInStatusText);
        System.exit(k.finish());
    }
}
