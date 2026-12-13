package shminterop.shmbridge.common;

/**
 * Live link facts reported by the status providers (pure Java). One instance per bridge process,
 * written by the link and the hub, read by {@code StatusProvider} / {@code LinkInfoProvider}.
 *
 * <p>Status columns (both bridges; a bridge without them is protocol 1):</p>
 * <ul>
 *   <li>{@code proto}: highest protocol this build speaks ({@link #PROTO}).</li>
 *   <li>{@code link_proto}: protocol of the current session: 0 none, 1 legacy, 2 secure.</li>
 *   <li>{@code auth}: {@code unassociated} | {@code legacy} | {@code associated} (peer pinned, no
 *   authenticated session yet) | {@code ok} (authenticated session up) | {@code peer_mismatch} (the
 *   peer presented a different key) | {@code handshake_failed} (any other TLS failure, e.g. the
 *   peer does not pin our key).</li>
 *   <li>{@code update}: "" or the role of the bridge that needs an update ({@code phone} |
 *   {@code watch}), when a legacy link shows the peer only speaks v1.</li>
 *   <li>{@code peer_app}: the peer's versionCode from its hello (-1 if unknown).</li>
 *   <li>{@code transport}: "" | {@code legacy} (v1, insecure RFCOMM) | {@code secure} (secure
 *   RFCOMM + TLS) | {@code insecure} (insecure RFCOMM + TLS).</li>
 * </ul>
 */
public final class LinkStatus {

    public static final int PROTO = 2;

    public static final String AUTH_UNASSOCIATED = "unassociated";
    public static final String AUTH_LEGACY = "legacy";
    public static final String AUTH_ASSOCIATED = "associated";
    public static final String AUTH_OK = "ok";
    public static final String AUTH_PEER_MISMATCH = "peer_mismatch";
    public static final String AUTH_HANDSHAKE_FAILED = "handshake_failed";

    public static final String TRANSPORT_LEGACY = "legacy";
    public static final String TRANSPORT_SECURE = "secure";
    public static final String TRANSPORT_INSECURE = "insecure";

    /** Column names added by protocol 2, in order. */
    public static final String[] COLUMNS = {
            "proto", "link_proto", "auth", "update", "peer_app", "id_spki", "id_fp", "peer_fp", "transport"};

    private final String peerRole;
    private volatile int linkProto;
    /** Protocol of the last session (kept after it ends, for {@link #update()}). */
    private volatile int lastProto;
    private volatile String transport = "";
    /** Last secure-link failure since the last authenticated session ("" = none). */
    private volatile String failure = "";
    private volatile int peerApp = -1;
    private volatile int peerProto;

    public LinkStatus(String peerRole) { this.peerRole = peerRole; }

    /** A session started: legacy (1) or secure (2), with its transport. */
    public synchronized void sessionUp(int proto, String transport) {
        linkProto = proto;
        lastProto = proto;
        if (proto == 2) peerProto = 0;
        this.transport = transport == null ? "" : transport;
        if (proto == 2) failure = "";
    }

    public synchronized void sessionDown() {
        linkProto = 0;
        transport = "";
    }

    /** A secure-link attempt failed ({@link #AUTH_PEER_MISMATCH} or {@link #AUTH_HANDSHAKE_FAILED}). */
    public void failed(String why) { failure = why == null ? "" : why; }

    /** The peer's accepted hello. */
    public synchronized void peerHello(Hello h) {
        peerApp = h.app;
        peerProto = h.proto;
    }

    /** A new association (or a revoke): failures from the previous peer no longer apply. */
    public synchronized void associationChanged() {
        failure = "";
        peerApp = -1;
        peerProto = 0;
        lastProto = 0;
    }

    public int linkProto() { return linkProto; }

    public String transport() { return transport; }

    public int peerApp() { return peerApp; }

    public String auth(AssociationStore.State state) {
        switch (state) {
            case UNASSOCIATED: return AUTH_UNASSOCIATED;
            case LEGACY_GRACE: return AUTH_LEGACY;
            default:
                if (linkProto == 2) return AUTH_OK;
                String f = failure;
                return f.isEmpty() ? AUTH_ASSOCIATED : f;
        }
    }

    /** Role of the bridge that needs an update, or "". Only a legacy session can tell: its peer's
     *  hello carries no {@code proto} 2 (kept until the next session or association change). */
    public String update() {
        return lastProto == 1 && peerProto > 0 && peerProto < PROTO ? peerRole : "";
    }
}
