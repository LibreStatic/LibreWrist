package shminterop.shmbridge.common;

import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Bridge identity public keys: P-256 SubjectPublicKeyInfo (SPKI) DER, its fingerprint and its
 * base64url form (pure Java, tested on the host JVM).
 *
 * <p>Only the exact uncompressed P-256 SPKI encoding (91 bytes) is accepted, and the point must be
 * on the curve. Fingerprint = SHA-256 of the SPKI DER as 64 lowercase hex characters (the first 16
 * are used in logs).</p>
 */
public final class PeerKeys {

    /** DER prefix of an uncompressed P-256 SPKI: SEQUENCE { id-ecPublicKey, prime256v1 } BIT STRING (66 bytes). */
    static final byte[] P256_SPKI_PREFIX = hex("3059301306072a8648ce3d020106082a8648ce3d030107034200");
    public static final int SPKI_LEN = 91;
    /** base64url without padding of 91 bytes. */
    static final Pattern B64URL_SPKI = Pattern.compile("[A-Za-z0-9_-]{122}");

    private static final BigInteger P = new BigInteger(
            "ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16);
    private static final BigInteger B = new BigInteger(
            "5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16);

    private PeerKeys() {}

    /** Throws IllegalArgumentException when {@code spki} is not a valid uncompressed P-256 SPKI. */
    public static void validate(byte[] spki) {
        if (spki == null || spki.length != SPKI_LEN) throw new IllegalArgumentException("not a P-256 key (length)");
        for (int i = 0; i < P256_SPKI_PREFIX.length; i++) {
            if (spki[i] != P256_SPKI_PREFIX[i]) throw new IllegalArgumentException("not a P-256 key (encoding)");
        }
        int off = P256_SPKI_PREFIX.length;
        if (spki[off] != 0x04) throw new IllegalArgumentException("not an uncompressed point");
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(spki, off + 1, off + 33));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(spki, off + 33, off + 65));
        if (x.compareTo(P) >= 0 || y.compareTo(P) >= 0) throw new IllegalArgumentException("coordinate out of range");
        // y^2 = x^3 - 3x + b (mod p)
        BigInteger lhs = y.multiply(y).mod(P);
        BigInteger rhs = x.pow(3).subtract(x.multiply(BigInteger.valueOf(3))).add(B).mod(P);
        if (!lhs.equals(rhs)) throw new IllegalArgumentException("point not on the curve");
        try {
            KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spki));
        } catch (Exception e) {
            throw new IllegalArgumentException("unparsable key", e);
        }
    }

    /** Strict base64url (no padding, 122 characters) → validated SPKI. */
    public static byte[] decode(String b64url) {
        if (b64url == null || !B64URL_SPKI.matcher(b64url).matches()) {
            throw new IllegalArgumentException("not a base64url P-256 key");
        }
        byte[] spki = Base64.getUrlDecoder().decode(b64url);
        validate(spki);
        return spki;
    }

    public static String encode(byte[] spki) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(spki);
    }

    /** The SPKI of a public key (e.g. a peer certificate's), validated. */
    public static byte[] spkiOf(PublicKey key) {
        byte[] spki = key == null ? null : key.getEncoded();
        validate(spki);
        return spki;
    }

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** SHA-256 of the SPKI DER, 64 lowercase hex characters. */
    public static String fingerprint(byte[] spki) {
        return toHex(sha256(spki));
    }

    /** The first 16 hex characters of a fingerprint (logs, status summaries). */
    public static String shortFp(String fp) {
        return fp == null ? "" : fp.substring(0, Math.min(16, fp.length()));
    }

    /** Constant-time comparison of two encoded keys. */
    public static boolean same(byte[] a, byte[] b) {
        return a != null && b != null && MessageDigest.isEqual(a, b);
    }

    static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
        return sb.toString();
    }

    static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }
}
