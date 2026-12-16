package shminterop.shmbridge.common;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Authorization policy of one {@code /__bridge__/} session (pure Java, tested on the host JVM).
 *
 * <ul>
 *   <li>Until the peer sends a valid hello ({@link #acceptHello}) the session is not ready: every
 *   frame except {@code hello} is dropped in both directions, so no state leaves this side before
 *   the peer introduced itself.</li>
 *   <li>Effective capabilities E = own ∩ peer, recomputed on every hello. A path that belongs to
 *   a capability ({@code notif/*}, {@code alarm/*}, {@code call/*}) passes only when that
 *   capability is in E, both for frames received and for frames sent.</li>
 *   <li>Each direction has a closed list of paths (what a phone may send to a watch and the
 *   reverse). Anything else is dropped.</li>
 * </ul>
 *
 * <p>The same policy runs on legacy (v1) and secure (v2) links. Operation-specific checks (a
 * notification id must have been mirrored, a call must be ringing...) are the hubs' job on top of
 * this.</p>
 */
public final class LinkPolicy {

    public static final String PREFIX = "/__bridge__/";
    public static final String HELLO = "hello";
    public static final String PING = "ping";

    public static final String NOTIF = "notif";
    public static final String ALARM = "alarm";
    public static final String CALL = "call";
    /** Do-not-disturb (interruption filter) mirrored both ways: the watch's bedtime mode is DND. */
    public static final String DND = "dnd";
    /** Canonical order of the capability names. */
    static final String[] ALL_CAPS = {NOTIF, ALARM, CALL, DND};

    public static final String ROLE_PHONE = "phone";
    public static final String ROLE_WATCH = "watch";

    /** Frame size limit before the peer's hello (a hello is well under 1 KB). */
    public static final int PRE_AUTH_MAX_FRAME = 4096;
    /** Frame size limit after the hello: 64 KiB of JSON (both hubs refuse to send more) plus path and header room. */
    public static final int MAX_FRAME = 70 * 1024;
    /** JSON cap per frame (sender side). */
    public static final int MAX_JSON = 64 * 1024;

    public enum Verdict { ALLOW, DROP_NOT_READY, DROP_CAP, DROP_UNKNOWN }

    /** phone → watch paths and the capability each one needs. */
    private static final Map<String, String> PHONE_TO_WATCH = new HashMap<>();
    /** watch → phone paths and the capability each one needs. */
    private static final Map<String, String> WATCH_TO_PHONE = new HashMap<>();

    static {
        for (String s : new String[] {"notif/post", "notif/remove", "notif/sync"}) PHONE_TO_WATCH.put(s, NOTIF);
        for (String s : new String[] {"alarm/next", "alarm/ring", "alarm/stop"}) PHONE_TO_WATCH.put(s, ALARM);
        PHONE_TO_WATCH.put("call/state", CALL);
        for (String s : new String[] {"notif/dismiss", "notif/action", "notif/reply", "notif/open"}) {
            WATCH_TO_PHONE.put(s, NOTIF);
        }
        for (String s : new String[] {"alarm/snooze", "alarm/dismiss"}) WATCH_TO_PHONE.put(s, ALARM);
        for (String s : new String[] {"call/answer", "call/reject", "call/pulled"}) WATCH_TO_PHONE.put(s, CALL);
        PHONE_TO_WATCH.put("dnd/state", DND);
        WATCH_TO_PHONE.put("dnd/state", DND);
    }

    private final String self;
    private final String peer;
    private final Map<String, String> inTable;
    private final Map<String, String> outTable;

    private volatile Set<String> own = Collections.emptySet();
    private volatile Set<String> peerCaps = Collections.emptySet();
    private volatile Set<String> effective = Collections.emptySet();
    private volatile Hello peerHello;

    public LinkPolicy(String selfRole) {
        if (ROLE_PHONE.equals(selfRole)) {
            self = ROLE_PHONE; peer = ROLE_WATCH; inTable = WATCH_TO_PHONE; outTable = PHONE_TO_WATCH;
        } else if (ROLE_WATCH.equals(selfRole)) {
            self = ROLE_WATCH; peer = ROLE_PHONE; inTable = PHONE_TO_WATCH; outTable = WATCH_TO_PHONE;
        } else {
            throw new IllegalArgumentException("role " + selfRole);
        }
    }

    public String selfRole() { return self; }

    public String peerRole() { return peer; }

    /** Own capabilities (unknown names dropped); E is recomputed. */
    public synchronized void setOwnCaps(Collection<String> caps) {
        own = Collections.unmodifiableSet(parseCaps(caps));
        recompute();
    }

    public Set<String> ownCaps() { return own; }

    /**
     * Takes a peer hello on a link that speaks {@code linkVersion}. Returns null when it was
     * accepted (the session becomes ready and E is recomputed), else the reason it was refused (the
     * session state does not change).
     */
    public synchronized String acceptHello(Hello h, int linkVersion) {
        if (h == null) return "unparsable";
        String why = h.invalidReason(peer, linkVersion);
        if (why != null) return why;
        peerHello = h;
        peerCaps = h.caps;
        recompute();
        return null;
    }

    /** New session (or session closed): nothing from the peer is known any more. */
    public synchronized void reset() {
        peerHello = null;
        peerCaps = Collections.emptySet();
        recompute();
    }

    public boolean isReady() { return peerHello != null; }

    /** The peer's last accepted hello, null before one arrived. */
    public Hello peerHello() { return peerHello; }

    public Set<String> peerCaps() { return peerCaps; }

    public Set<String> effectiveCaps() { return effective; }

    public boolean allows(String cap) { return effective.contains(cap); }

    private void recompute() {
        Set<String> e = new LinkedHashSet<>();
        if (peerHello != null) {
            for (String c : ALL_CAPS) if (own.contains(c) && peerCaps.contains(c)) e.add(c);
        }
        effective = Collections.unmodifiableSet(e);
    }

    /** Verdict for a frame received from the peer; {@code sub} is the path without {@link #PREFIX}. */
    public Verdict incoming(String sub) { return verdict(sub, inTable); }

    /** Verdict for a frame this side wants to send. */
    public Verdict outgoing(String sub) { return verdict(sub, outTable); }

    private Verdict verdict(String sub, Map<String, String> table) {
        if (sub == null) return Verdict.DROP_UNKNOWN;
        if (HELLO.equals(sub)) return Verdict.ALLOW;
        String cap = table.get(sub);
        if (cap == null) return Verdict.DROP_UNKNOWN;
        if (peerHello == null) return Verdict.DROP_NOT_READY;
        return effective.contains(cap) ? Verdict.ALLOW : Verdict.DROP_CAP;
    }

    /** The path without {@link #PREFIX}; null when the path is outside the channel. */
    public static String sub(String path) {
        if (path == null || !path.startsWith(PREFIX)) return null;
        return path.substring(PREFIX.length());
    }

    /** Known capability names only, in canonical order. */
    public static Set<String> parseCaps(Collection<String> names) {
        Set<String> in = new LinkedHashSet<>();
        if (names != null) for (String n : names) if (n != null) in.add(n.trim());
        Set<String> out = new LinkedHashSet<>();
        for (String c : ALL_CAPS) if (in.contains(c)) out.add(c);
        return out;
    }

    /** Comma-separated list (canonical order); unknown names dropped. */
    public static Set<String> parseCsv(String csv) {
        Set<String> raw = new LinkedHashSet<>();
        if (csv != null) for (String s : csv.split(",")) raw.add(s.trim());
        return parseCaps(raw);
    }

    public static String csv(Set<String> caps) {
        StringBuilder sb = new StringBuilder();
        for (String c : ALL_CAPS) {
            if (!caps.contains(c)) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(c);
        }
        return sb.toString();
    }
}
