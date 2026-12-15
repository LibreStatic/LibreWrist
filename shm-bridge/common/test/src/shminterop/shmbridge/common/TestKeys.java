package shminterop.shmbridge.common;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;

/** Software P-256 identities (keytool, PKCS12 in {@code test.work}) and loopback socket pairs for the host TLS tests. */
public final class TestKeys {

    private TestKeys() {}

    public static final class Id {
        public final PrivateKey key;
        public final X509Certificate cert;
        public final byte[] spki;

        Id(PrivateKey key, X509Certificate cert) {
            this.key = key;
            this.cert = cert;
            this.spki = cert.getPublicKey().getEncoded();
        }
    }

    public static Id make(String name) throws Exception {
        File dir = new File(System.getProperty("test.work", System.getProperty("java.io.tmpdir")));
        dir.mkdirs();
        File ks = new File(dir, name + ".p12");
        ks.delete();
        String keytool = new File(System.getProperty("java.home"), "bin/keytool").getPath();
        Process p = new ProcessBuilder(keytool, "-genkeypair", "-alias", "id", "-keyalg", "EC",
                "-groupname", "secp256r1", "-sigalg", "SHA256withECDSA", "-dname", "CN=" + name,
                "-validity", "1", "-storetype", "PKCS12", "-keystore", ks.getPath(),
                "-storepass", "testpass", "-keypass", "testpass")
                .redirectErrorStream(true).start();
        byte[] outp = p.getInputStream().readAllBytes();
        if (p.waitFor() != 0) throw new IllegalStateException("keytool: " + new String(outp));
        KeyStore k = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(ks)) { k.load(in, "testpass".toCharArray()); }
        return new Id((PrivateKey) k.getKey("id", "testpass".toCharArray()), (X509Certificate) k.getCertificate("id"));
    }

    /** Connected loopback socket pair: [0] server side ("phone"), [1] client side ("watch"). */
    public static Socket[] pair() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Socket c = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort());
            Socket s = ss.accept();
            s.setSoTimeout(15000);
            c.setSoTimeout(15000);
            return new Socket[] {s, c};
        }
    }
}
