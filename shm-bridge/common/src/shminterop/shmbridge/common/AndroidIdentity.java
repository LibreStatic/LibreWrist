package shminterop.shmbridge.common;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;

import java.math.BigInteger;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Date;

import javax.security.auth.x500.X500Principal;

/**
 * This bridge's identity: a non-exportable P-256 key in AndroidKeyStore (alias {@link #ALIAS})
 * with the self-signed certificate the keystore makes for it. The private key never leaves the
 * keystore; TLS signs with it through the platform provider. Created on first use; it survives
 * app updates (same UID) and is removed with the app.
 *
 * <p>Digests NONE and SHA-256: the TLS stack signs pre-hashed data ({@code NONEwithECDSA}) when
 * the key is not extractable.</p>
 */
public final class AndroidIdentity {

    public static final String ALIAS = "shmbridge-id";
    static final String TAG = "SHMBridgeComms";

    public final PrivateKey key;
    public final X509Certificate cert;
    public final byte[] spki;
    public final String fp;

    private static AndroidIdentity cached;

    private AndroidIdentity(PrivateKey key, X509Certificate cert) {
        this.key = key;
        this.cert = cert;
        this.spki = PeerKeys.spkiOf(cert.getPublicKey());
        this.fp = PeerKeys.fingerprint(spki);
    }

    /** The identity, created on first use. {@code role} only names the certificate subject. */
    public static synchronized AndroidIdentity get(String role) throws Exception {
        if (cached != null) return cached;
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        AndroidIdentity id = load(ks);
        if (id == null) {
            if (ks.containsAlias(ALIAS)) {
                Log.w(TAG, "identity: damaged keystore entry, making a new key (the patcher re-links)");
                ks.deleteEntry(ALIAS);
            }
            generate(role);
            id = load(ks);
            if (id == null) throw new IllegalStateException("identity key not readable after creation");
            Log.i(TAG, "identity: new key " + PeerKeys.shortFp(id.fp));
        }
        cached = id;
        return id;
    }

    /** The identity's public key, or null when the keystore failed (logged). */
    public static byte[] spkiOrNull(String role) {
        try {
            return get(role).spki;
        } catch (Exception e) {
            Log.w(TAG, "identity: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static AndroidIdentity load(KeyStore ks) {
        try {
            if (!ks.containsAlias(ALIAS)) return null;
            java.security.Key k = ks.getKey(ALIAS, null);
            Certificate c = ks.getCertificate(ALIAS);
            if (!(k instanceof PrivateKey) || !(c instanceof X509Certificate)) return null;
            return new AndroidIdentity((PrivateKey) k, (X509Certificate) c);
        } catch (Exception e) {
            return null;
        }
    }

    private static void generate(String role) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
        g.initialize(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .setCertificateSubject(new X500Principal("CN=shmbridge-" + role))
                .setCertificateSerialNumber(BigInteger.ONE)
                // The peer pins the key, not the certificate: validity is never checked.
                .setCertificateNotBefore(new Date(1577836800000L))   // 2020-01-01
                .setCertificateNotAfter(new Date(4102444800000L))    // 2100-01-01
                .build());
        g.generateKeyPair();
    }
}
