package shminterop.shmbridge.common;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.UUID;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Secure link (protocol 2) settings: mutual TLS 1.3 with exactly one pinned peer key, on the
 * platform TLS provider (pure Java; no extra library).
 *
 * <ul>
 *   <li>The phone is the TLS server and requires a client certificate; the watch is the client.</li>
 *   <li>Each side presents its identity certificate (self-signed, made by the keystore) and accepts
 *   only a peer certificate whose public key equals the pinned one. Names, issuers and validity are
 *   not looked at, so the clock does not matter; the TLS handshake proves possession of the key.</li>
 *   <li>ALPN {@link #ALPN} binds the protocol version into the authenticated handshake.</li>
 *   <li>A fresh {@link SSLContext} per connection: no session cache, so no resumption, and a
 *   changed pin applies at the next handshake.</li>
 * </ul>
 */
public final class BridgeTls {

    public static final String ALPN = "shmbridge/2";
    public static final String PROTOCOL = "TLSv1.3";
    /** A handshake that has not finished by then is cut (RFCOMM has no read timeout). */
    public static final long HANDSHAKE_TIMEOUT_MS = 20_000;

    /** Legacy (v1) service: insecure RFCOMM, no TLS. Only for installs in legacy grace. */
    public static final UUID UUID_V1 = UUID.fromString("8b6d5c1e-3a24-4c0d-9f1b-6a7e2d5c4b3b");
    /** Protocol 2 over secure RFCOMM (authenticated link key); preferred. */
    public static final UUID UUID_V2_SECURE = UUID.fromString("5f1c2a8e-7d43-4b0e-a9c6-3e2d8b71f405");
    /** Protocol 2 over insecure RFCOMM, when the bond cannot carry a secure socket. TLS is the same. */
    public static final UUID UUID_V2_INSECURE = UUID.fromString("c3a94e17-0b6d-4f28-8e5a-91d7f2b6a3c8");

    static final String ALIAS = "id";

    private BridgeTls() {}

    /** A new engine for one connection. */
    public static SSLEngine engine(boolean client, PrivateKey key, X509Certificate cert, byte[] pinnedSpki)
            throws GeneralSecurityException {
        PeerKeys.validate(pinnedSpki);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(new KeyManager[] {new SingleKeyManager(key, cert)},
                new TrustManager[] {new PinnedTrustManager(pinnedSpki)}, null);
        SSLEngine e = ctx.createSSLEngine();
        e.setUseClientMode(client);
        if (!Arrays.asList(e.getSupportedProtocols()).contains(PROTOCOL)) {
            throw new GeneralSecurityException("TLS 1.3 not available");
        }
        e.setEnabledProtocols(new String[] {PROTOCOL});
        SSLParameters p = e.getSSLParameters();
        p.setProtocols(new String[] {PROTOCOL});
        p.setApplicationProtocols(new String[] {ALPN});
        p.setEndpointIdentificationAlgorithm(null);
        if (!client) p.setNeedClientAuth(true);
        e.setSSLParameters(p);
        return e;
    }

    /**
     * Checks a finished handshake again: TLS 1.3, ALPN {@link #ALPN}, peer key equal to the pin
     * (the trust manager already checked it; this guards against a provider that skipped it).
     */
    public static void verify(SSLEngine e, byte[] pinnedSpki) throws SSLException {
        SSLSession s = e.getSession();
        if (!PROTOCOL.equals(s.getProtocol())) throw new SSLException("protocol " + s.getProtocol());
        String alpn = e.getApplicationProtocol();
        if (!ALPN.equals(alpn)) throw new SSLException("application protocol " + alpn);
        java.security.cert.Certificate[] chain = s.getPeerCertificates();
        if (chain == null || chain.length == 0) throw new SSLException("no peer certificate");
        if (!PeerKeys.same(chain[0].getPublicKey().getEncoded(), pinnedSpki)) {
            throw new SSLException("peer key changed");
        }
    }

    /** True when {@code t} (or a cause) says the peer showed a key other than the pinned one. */
    public static boolean isPeerMismatch(Throwable t) {
        for (int i = 0; t != null && i < 10; i++, t = t.getCause()) {
            if (t instanceof PeerMismatchException) return true;
        }
        return false;
    }

    /** The peer presented a certificate whose key is not the pinned one. */
    public static final class PeerMismatchException extends CertificateException {
        PeerMismatchException(String m) { super(m); }
    }

    /** Trusts exactly one public key (SPKI), whatever the certificate around it says. */
    static final class PinnedTrustManager extends X509ExtendedTrustManager {
        private final byte[] pin;

        PinnedTrustManager(byte[] pin) { this.pin = pin.clone(); }

        private void check(X509Certificate[] chain) throws CertificateException {
            if (chain == null || chain.length == 0) throw new CertificateException("no peer certificate");
            byte[] spki = chain[0].getPublicKey().getEncoded();
            if (!PeerKeys.same(spki, pin)) {
                throw new PeerMismatchException("peer key " + PeerKeys.shortFp(PeerKeys.fingerprint(spki))
                        + " is not the pinned one");
            }
        }

        @Override public void checkClientTrusted(X509Certificate[] c, String a, Socket s) throws CertificateException { check(c); }
        @Override public void checkServerTrusted(X509Certificate[] c, String a, Socket s) throws CertificateException { check(c); }
        @Override public void checkClientTrusted(X509Certificate[] c, String a, SSLEngine e) throws CertificateException { check(c); }
        @Override public void checkServerTrusted(X509Certificate[] c, String a, SSLEngine e) throws CertificateException { check(c); }
        @Override public void checkClientTrusted(X509Certificate[] c, String a) throws CertificateException { check(c); }
        @Override public void checkServerTrusted(X509Certificate[] c, String a) throws CertificateException { check(c); }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    /** Presents the bridge's one identity (EC key types only). */
    static final class SingleKeyManager extends X509ExtendedKeyManager {
        private final PrivateKey key;
        private final X509Certificate cert;

        SingleKeyManager(PrivateKey key, X509Certificate cert) {
            this.key = key;
            this.cert = cert;
        }

        private static boolean ec(String keyType) {
            return keyType != null && keyType.toUpperCase(java.util.Locale.ROOT).startsWith("EC");
        }

        private static String pick(String[] keyTypes) {
            if (keyTypes == null) return ALIAS;
            for (String t : keyTypes) if (ec(t)) return ALIAS;
            return null;
        }

        @Override public String chooseEngineClientAlias(String[] t, Principal[] i, SSLEngine e) { return pick(t); }
        @Override public String chooseEngineServerAlias(String t, Principal[] i, SSLEngine e) { return ec(t) ? ALIAS : null; }
        @Override public String chooseClientAlias(String[] t, Principal[] i, Socket s) { return pick(t); }
        @Override public String chooseServerAlias(String t, Principal[] i, Socket s) { return ec(t) ? ALIAS : null; }
        @Override public String[] getClientAliases(String t, Principal[] i) { return ec(t) ? new String[] {ALIAS} : null; }
        @Override public String[] getServerAliases(String t, Principal[] i) { return ec(t) ? new String[] {ALIAS} : null; }
        @Override public X509Certificate[] getCertificateChain(String a) { return ALIAS.equals(a) ? new X509Certificate[] {cert} : null; }
        @Override public PrivateKey getPrivateKey(String a) { return ALIAS.equals(a) ? key : null; }
    }
}
