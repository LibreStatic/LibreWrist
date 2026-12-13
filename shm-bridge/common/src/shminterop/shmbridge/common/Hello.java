package shminterop.shmbridge.common;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * A peer's {@code /__bridge__/hello}, already parsed from JSON by the hub (pure Java: no
 * {@code org.json} here, so it runs on the host JVM).
 *
 * <p>v1: {@code {"v":1,"role":"phone|watch","caps":[...]}}. Builds that also speak v2 add
 * {@code "proto":2} and {@code "app":<versionCode>} to their v1 hello (v1 peers ignore unknown
 * keys), so a legacy link can tell which side still needs an update. v2 (inside TLS only):
 * {@code {"v":2,"role","app","caps"}}.</p>
 */
public final class Hello {

    public final int v;
    public final String role;
    /** Peer versionCode; -1 when the hello does not carry it. */
    public final int app;
    /** Highest protocol the peer build speaks: {@code max(v, proto)}. */
    public final int proto;
    /** Known capability names only, in canonical order. */
    public final Set<String> caps;

    private Hello(int v, String role, int app, int proto, Set<String> caps) {
        this.v = v;
        this.role = role;
        this.app = app;
        this.proto = Math.max(v, proto);
        this.caps = caps;
    }

    /** @param caps raw names from the JSON array (unknown names are dropped). */
    public static Hello of(int v, String role, int app, int proto, Collection<String> caps) {
        return new Hello(v, role == null ? "" : role, app, proto,
                Collections.unmodifiableSet(LinkPolicy.parseCaps(caps)));
    }

    /**
     * Why this hello is not acceptable from a peer expected to have {@code expectedRole} on a link
     * that speaks {@code linkVersion}; null when it is valid. A v2 link only takes {@code v == 2};
     * a legacy link takes {@code v == 1}.
     */
    public String invalidReason(String expectedRole, int linkVersion) {
        if (!expectedRole.equals(role)) return "role " + (role.isEmpty() ? "missing" : "mismatch");
        if (v != linkVersion) return "version " + v + " on a v" + linkVersion + " link";
        return null;
    }

    /** Same names in canonical order, as a mutable copy. */
    public Set<String> capsCopy() { return new LinkedHashSet<>(caps); }
}
