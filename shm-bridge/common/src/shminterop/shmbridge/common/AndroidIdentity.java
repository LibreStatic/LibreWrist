package shminterop.shmbridge.common;

import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Log;

import java.math.BigInteger;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.PrivateKey;
import java.security.UnrecoverableKeyException;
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

    /**
     * Before API 33 the keystore cannot say that an entry is corrupted: an unreadable key only shows as
     * {@link UnrecoverableKeyException}. After this many in a row, at least {@link #OLD_API_SPACING_MS}
     * apart, in one process, the entry counts as unusable so it is not stuck forever.
     */
    static final int OLD_API_FAILURES = 3;
    static final long OLD_API_SPACING_MS = 60_000L;
    private static int oldApiFailures;
    private static long lastOldApiFailureAt;

    private AndroidIdentity(PrivateKey key, X509Certificate cert) {
        this.key = key;
        this.cert = cert;
        this.spki = PeerKeys.spkiOf(cert.getPublicKey());
        this.fp = PeerKeys.fingerprint(spki);
    }

    /**
     * The identity, created on first use. {@code role} only names the certificate subject.
     *
     * <p>A new key is made only when there is none, or when the entry can never work again (see
     * {@link #load}): a new key means the peer no longer recognizes this bridge until the patcher
     * links them again. Any other keystore error (keystore restarting, a system error after an OS
     * update) is thrown: this attempt fails, the key is kept and the next attempt tries again.</p>
     */
    public static synchronized AndroidIdentity get(String role) throws Exception {
        if (cached != null) return cached;
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        AndroidIdentity id;
        try {
            id = load(ks);
        } catch (UnusableEntry e) {
            Log.w(TAG, "identity: unusable keystore entry (" + e.getMessage()
                    + "), making a new key (the patcher re-links)");
            ks.deleteEntry(ALIAS);
            id = null;
        }
        if (id == null) {
            generate(role);
            try {
                id = load(ks);
            } catch (UnusableEntry e) {
                throw new IllegalStateException("new identity key unusable: " + e.getMessage());
            }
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

    /** The entry exists but can never work again: only then is it replaced. */
    private static final class UnusableEntry extends Exception {
        UnusableEntry(String why) { super(why); }
    }

    /**
     * The stored identity, or null when there is none.
     *
     * @throws UnusableEntry the entry is of the wrong kind, or the keystore says it is corrupted or gone
     * @throws Exception any other (possibly transient) keystore error; the entry is left alone
     */
    private static AndroidIdentity load(KeyStore ks) throws Exception {
        if (!ks.containsAlias(ALIAS)) return null;
        java.security.Key k;
        try {
            k = ks.getKey(ALIAS, null);
        } catch (UnrecoverableKeyException e) {
            if (permanent(e)) throw new UnusableEntry("key: " + e.getClass().getSimpleName());
            if (Build.VERSION.SDK_INT < 33 && repeatedOnOldApi(System.currentTimeMillis())) {
                throw new UnusableEntry("key unreadable " + OLD_API_FAILURES + " times");
            }
            throw e;
        }
        oldApiFailures = 0;
        if (k == null) return null; // the keystore reports no such key
        if (!(k instanceof PrivateKey)) throw new UnusableEntry("not a private key");
        Certificate c = ks.getCertificate(ALIAS);
        // A null certificate is also what the platform returns on a failed keystore read: not proof.
        if (c == null) throw new KeyStoreException("identity certificate unavailable");
        if (!(c instanceof X509Certificate) || !"EC".equals(c.getPublicKey().getAlgorithm())) {
            throw new UnusableEntry("not an EC certificate");
        }
        try {
            return new AndroidIdentity((PrivateKey) k, (X509Certificate) c);
        } catch (IllegalArgumentException e) {
            throw new UnusableEntry("not a P-256 key");
        }
    }

    /** Counts an unreadable key before API 33; true once it has failed often enough, spaced out. */
    static boolean repeatedOnOldApi(long now) {
        if (oldApiFailures == 0 || now - lastOldApiFailureAt >= OLD_API_SPACING_MS) {
            oldApiFailures++;
            lastOldApiFailureAt = now;
        }
        if (oldApiFailures < OLD_API_FAILURES) return false;
        oldApiFailures = 0;
        return true;
    }

    /** True when {@code e} says the key is invalidated, corrupted or gone (not a transient failure). */
    private static boolean permanent(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof KeyPermanentlyInvalidatedException) return true;
            if (Build.VERSION.SDK_INT >= 33 && t instanceof android.security.KeyStoreException) {
                int code = ((android.security.KeyStoreException) t).getNumericErrorCode();
                return code == android.security.KeyStoreException.ERROR_KEY_CORRUPTED
                        || code == android.security.KeyStoreException.ERROR_KEY_DOES_NOT_EXIST;
            }
            if (t.getCause() == t) break;
        }
        return false;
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
