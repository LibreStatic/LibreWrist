package shminterop.shmbridge.common;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * The one peer this bridge trusts, and the link mode (pure Java over a small key-value store;
 * on Android {@code AndroidPrefs} backs it with private SharedPreferences written with commit()).
 *
 * <table>
 *   <tr><th>Key</th><th>Value</th></tr>
 *   <tr><td>{@code peer_spki}</td><td>base64url of the peer's P-256 SPKI</td></tr>
 *   <tr><td>{@code peer_fp}</td><td>SHA-256 hex of it</td></tr>
 *   <tr><td>{@code since}</td><td>epoch ms of the association</td></tr>
 *   <tr><td>{@code legacy}</td><td>{@code allowed} | {@code off}; sticky {@code off} once
 *   associated or revoked, and from the start on a fresh install</td></tr>
 *   <tr><td>{@code gen}</td><td>bumped on every change; a live session closes when it moves</td></tr>
 * </table>
 *
 * <p>States: {@link State#ASSOCIATED} (a peer key is pinned: secure link only),
 * {@link State#LEGACY_GRACE} (upgraded from a v1 build and never associated: legacy link with the
 * authorization fixes), {@link State#UNASSOCIATED} (fresh install or revoked: no link). Nothing
 * here can move an install back to the legacy link; only clearing the app's data can.</p>
 */
public final class AssociationStore {

    /** Minimal persistent key-value store; {@code commit} applies all changes or none. */
    public interface KV {
        String get(String key);
        boolean commit(Map<String, String> put, Collection<String> remove);
    }

    public enum State { LEGACY_GRACE, UNASSOCIATED, ASSOCIATED }

    static final String K_PEER_SPKI = "peer_spki";
    static final String K_PEER_FP = "peer_fp";
    static final String K_SINCE = "since";
    static final String K_LEGACY = "legacy";
    static final String K_GEN = "gen";
    static final String ALLOWED = "allowed";
    static final String OFF = "off";

    private final KV kv;

    public AssociationStore(KV kv) { this.kv = kv; }

    /**
     * Decides the legacy mode once, at the first run of a build that knows about associations:
     * an install that was updated (from a v1 build) keeps the legacy link until it is associated; a
     * fresh install never speaks it. Later calls do nothing.
     */
    public synchronized void initMode(boolean upgradedInstall) {
        if (kv.get(K_LEGACY) != null) return;
        Map<String, String> put = new HashMap<>();
        put.put(K_LEGACY, upgradedInstall && kv.get(K_PEER_SPKI) == null ? ALLOWED : OFF);
        if (!kv.commit(put, Collections.<String>emptyList())) throw new IllegalStateException("store not written");
    }

    public synchronized State state() {
        if (peerSpki() != null) return State.ASSOCIATED;
        return ALLOWED.equals(kv.get(K_LEGACY)) ? State.LEGACY_GRACE : State.UNASSOCIATED;
    }

    /** The pinned peer key, null when none (or the stored value is damaged). */
    public synchronized byte[] peerSpki() {
        String b = kv.get(K_PEER_SPKI);
        if (b == null) return null;
        try {
            return PeerKeys.decode(b);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Fingerprint of the pinned key, "" when none. */
    public synchronized String peerFp() {
        byte[] spki = peerSpki();
        return spki == null ? "" : PeerKeys.fingerprint(spki);
    }

    public synchronized long since() {
        try { return Long.parseLong(kv.get(K_SINCE)); } catch (Exception e) { return 0; }
    }

    public synchronized int gen() {
        try { return Integer.parseInt(kv.get(K_GEN)); } catch (Exception e) { return 0; }
    }

    /**
     * Pins {@code spki} as the only peer and turns the legacy link off for good. Re-pinning the key
     * already pinned changes nothing (no gen bump, so a live session stays up). Returns the
     * fingerprint.
     *
     * @throws IllegalArgumentException when the key is invalid or is this bridge's own key
     */
    public synchronized String associate(byte[] spki, byte[] ownSpki) {
        PeerKeys.validate(spki);
        if (PeerKeys.same(spki, ownSpki)) throw new IllegalArgumentException("this is the bridge's own key");
        String fp = PeerKeys.fingerprint(spki);
        byte[] cur = peerSpki();
        if (cur != null && Arrays.equals(cur, spki) && OFF.equals(kv.get(K_LEGACY))) return fp;
        Map<String, String> put = new HashMap<>();
        put.put(K_PEER_SPKI, PeerKeys.encode(spki));
        put.put(K_PEER_FP, fp);
        put.put(K_SINCE, String.valueOf(System.currentTimeMillis()));
        put.put(K_LEGACY, OFF);
        put.put(K_GEN, String.valueOf(gen() + 1));
        if (!kv.commit(put, Collections.<String>emptyList())) throw new IllegalStateException("store not written");
        return fp;
    }

    /** Forgets the peer (legacy stays off: the bridge stops linking until it is associated again).
     *  Returns whether a peer was pinned. */
    public synchronized boolean revoke() {
        boolean had = kv.get(K_PEER_SPKI) != null;
        Map<String, String> put = new HashMap<>();
        put.put(K_LEGACY, OFF);
        put.put(K_GEN, String.valueOf(gen() + 1));
        if (!kv.commit(put, Arrays.asList(K_PEER_SPKI, K_PEER_FP, K_SINCE))) {
            throw new IllegalStateException("store not written");
        }
        return had;
    }

    /** In-memory store (tests). */
    public static final class MemoryKV implements KV {
        public final Map<String, String> map = new HashMap<>();
        public boolean failWrites;

        @Override public synchronized String get(String key) { return map.get(key); }

        @Override public synchronized boolean commit(Map<String, String> put, Collection<String> remove) {
            if (failWrites) return false;
            for (String k : remove) map.remove(k);
            map.putAll(put);
            return true;
        }
    }
}
