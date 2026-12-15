package shminterop.shmbridge.common;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The provisioning calls both status providers answer (pure Java; the providers check the caller
 * and turn the result into a Bundle). Only public keys move: the patcher reads each bridge's
 * {@code id_spki} from its status and hands it to the other bridge.
 *
 * <ul>
 *   <li>{@code associate} (arg: the peer's SPKI as base64url) pins that key, turns the legacy link
 *   off for good and restarts the link when the pin changed.</li>
 *   <li>{@code revoke} forgets the peer; the bridge stops linking.</li>
 *   <li>{@code identity} returns this bridge's own key (also in the status query).</li>
 * </ul>
 *
 * <p>Result keys: {@code ok} ("true"/"false"), {@code error} (on failure), {@code peer_fp},
 * {@code id_fp}, {@code id_spki}, {@code changed} ("true" when the association changed, so the
 * caller must restart the link).</p>
 */
public final class Provisioning {

    public static final String ASSOCIATE = "associate";
    public static final String REVOKE = "revoke";
    public static final String IDENTITY = "identity";

    private Provisioning() {}

    /** @param ownSpki this bridge's identity key, null when the keystore failed */
    public static Map<String, String> handle(String method, String arg, AssociationStore store, byte[] ownSpki) {
        Map<String, String> r = new LinkedHashMap<>();
        try {
            if (ASSOCIATE.equals(method)) {
                if (ownSpki == null) return fail(r, "no identity key on this bridge");
                byte[] spki = PeerKeys.decode(arg == null ? null : arg.trim());
                int gen = store.gen();
                String fp = store.associate(spki, ownSpki);
                r.put("ok", "true");
                r.put("peer_fp", fp);
                r.put("changed", String.valueOf(store.gen() != gen));
            } else if (REVOKE.equals(method)) {
                store.revoke();  // always bumps gen: any live session closes
                r.put("ok", "true");
                r.put("peer_fp", "");
                r.put("changed", "true");
            } else if (IDENTITY.equals(method)) {
                if (ownSpki == null) return fail(r, "no identity key on this bridge");
                r.put("ok", "true");
            } else {
                return fail(r, "unknown method");
            }
            if (ownSpki != null) {
                r.put("id_spki", PeerKeys.encode(ownSpki));
                r.put("id_fp", PeerKeys.fingerprint(ownSpki));
            }
            return r;
        } catch (IllegalArgumentException | IllegalStateException e) {
            return fail(r, e.getMessage());
        }
    }

    private static Map<String, String> fail(Map<String, String> r, String why) {
        r.clear();
        r.put("ok", "false");
        r.put("error", why == null ? "failed" : why);
        return r;
    }
}
