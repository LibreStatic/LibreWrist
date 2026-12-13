package io.openshm.patcher.adb

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.security.auth.x500.X500Principal
import org.bouncycastle.x509.X509V3CertificateGenerator

/**
 * The app's ADB identity: one RSA-2048 key and a self-signed certificate, generated on first use
 * and kept in the app's private no-backup storage.
 *
 * Security notes for review:
 * - Key generation and signing use the JCA ([KeyPairGenerator], Signature through the generator).
 *   Nothing here implements cryptography.
 * - The private key (PKCS#8) lives only in [dir]/[KEY_FILE]. The directory is under
 *   `noBackupFilesDir`, so it is excluded from backups and is not readable by other apps. Files are
 *   additionally restricted to the owner where the filesystem allows it.
 * - Damaged files raise [AdbException.IdentityUnreadable]; a new key replaces them only through
 *   [replaceUnreadable], after the user agreed to pair again.
 * - Key material is never logged, never put in exception messages, and never returned as text.
 *   [fingerprint] exposes only a SHA-256 digest of the public key.
 * - All instances for one directory share one process-wide lock, so concurrent first runs cannot
 *   interleave. Every read re-loads the files under that lock and checks that the certificate's
 *   public key matches the private key.
 * - Write order: certificate first, then key, each fsynced before its rename. The only partial
 *   state a crash can leave is a lone certificate, which counts as "not created yet".
 */
class AdbKeyStore(val dir: File) {
    private val lock: Any = lockFor(dir)

    private class Identity(val privateKey: PrivateKey, val certificate: X509Certificate)

    /** The private key, creating the identity on first use. */
    fun privateKey(): PrivateKey = synchronized(lock) { identity().privateKey }

    /** The self-signed certificate wrapping the public key. */
    fun certificate(): X509Certificate = synchronized(lock) { identity().certificate }

    /** Lowercase hex SHA-256 of the public key, safe to show or log. */
    fun fingerprint(): String = synchronized(lock) {
        MessageDigest.getInstance("SHA-256").digest(identity().certificate.publicKey.encoded)
            .joinToString("") { "%02x".format(it) }
    }

    /** True when the key and its certificate are on disk. Never creates anything. */
    fun exists(): Boolean = synchronized(lock) { File(dir, KEY_FILE).isFile && File(dir, CERT_FILE).isFile }

    /** What is on disk, without creating anything. */
    fun status(): KeyStatus = synchronized(lock) {
        val keyFile = File(dir, KEY_FILE)
        when {
            !keyFile.exists() -> KeyStatus.Missing
            !File(dir, CERT_FILE).isFile -> KeyStatus.Unreadable
            else -> try {
                load(keyFile, File(dir, CERT_FILE))
                KeyStatus.Ready
            } catch (e: AdbException.IdentityUnreadable) {
                KeyStatus.Unreadable
            }
        }
    }

    /** [fingerprint] of the key on disk, or null when there is none yet. Never creates a key. */
    fun fingerprintIfExists(): String? = synchronized(lock) { if (exists()) fingerprint() else null }

    /**
     * The fingerprint Android shows for this key under Wireless debugging > Paired devices: MD5 of
     * the ADB public key encoding, as upper-case hex pairs joined by colons. Display only.
     */
    fun androidFingerprint(): String = synchronized(lock) {
        val pub = identity().certificate.publicKey as RSAPublicKey
        MessageDigest.getInstance("MD5").digest(AdbPublicKeyEncoding.encode(pub))
            .joinToString(":") { "%02X".format(it) }
    }

    /** [androidFingerprint] of the key on disk, or null when there is none yet. Never creates a key. */
    fun androidFingerprintIfExists(): String? = synchronized(lock) { if (exists()) androidFingerprint() else null }

    /**
     * Deletes the identity ("forget on this phone"). Devices that paired with it will need to pair
     * again. The next use creates a new key; [LibAdbTlsGate] makes libadb pick it up.
     */
    fun reset() = synchronized(lock) {
        File(dir, KEY_FILE).delete()
        File(dir, CERT_FILE).delete()
    }

    /**
     * Replaces an unreadable identity with a new one, for when the user agreed to pair again. The
     * damaged files are kept next to it as `*.broken` (an earlier copy is overwritten), never
     * silently deleted. Does nothing to a readable key. Returns the new [fingerprint].
     */
    fun replaceUnreadable(): String = synchronized(lock) {
        if (status() != KeyStatus.Unreadable) return fingerprint()
        for (name in listOf(KEY_FILE, CERT_FILE)) {
            val file = File(dir, name)
            if (!file.exists()) continue
            val broken = File(dir, "$name.broken")
            broken.delete()
            if (!file.renameTo(broken)) throw IOException("Cannot move the damaged ADB key file aside")
        }
        fingerprint()
    }

    private fun identity(): Identity {
        val keyFile = File(dir, KEY_FILE)
        val certFile = File(dir, CERT_FILE)
        return when {
            keyFile.isFile && certFile.isFile -> load(keyFile, certFile)
            keyFile.exists() -> throw AdbException.IdentityUnreadable()
            // Nothing, or a lone certificate left by an interrupted first run: not created yet.
            else -> generate(keyFile, certFile)
        }
    }

    private fun load(keyFile: File, certFile: File): Identity {
        val unreadable = AdbException.IdentityUnreadable()
        val key: PrivateKey
        val cert: X509Certificate
        try {
            key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            cert = parseCertificate(certFile.readBytes())
        } catch (e: Exception) {
            // Deliberately no cause: it could echo file contents.
            throw unreadable
        }
        val priv = key as? RSAPrivateKey
        val pub = cert.publicKey as? RSAPublicKey
        if (priv == null || pub == null || priv.modulus != pub.modulus) throw unreadable
        return Identity(key, cert)
    }

    @Suppress("DEPRECATION")
    private fun generate(keyFile: File, certFile: File): Identity {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create the ADB key directory")
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(KEY_BITS, SecureRandom())
        val pair = generator.generateKeyPair()

        val subject = X500Principal("CN=OpenSHM Patcher")
        val now = System.currentTimeMillis()
        val certGen = X509V3CertificateGenerator()
        certGen.setSerialNumber(BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE))
        certGen.setIssuerDN(subject)
        certGen.setSubjectDN(subject)
        certGen.setNotBefore(Date(now - DAY_MS))
        certGen.setNotAfter(Date(now + VALID_DAYS * DAY_MS))
        certGen.setPublicKey(pair.public)
        certGen.setSignatureAlgorithm("SHA256withRSA")
        val generated = certGen.generate(pair.private)
        // Re-parse through the platform factory so only plain DER is persisted and used.
        val certDer = generated.encoded
        val cert = parseCertificate(certDer)

        // Certificate first, key last: the key file's existence is the "created" marker.
        writePrivate(certFile, certDer)
        writePrivate(keyFile, pair.private.encoded)
        return Identity(pair.private, cert)
    }

    private fun parseCertificate(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    private fun writePrivate(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.delete()
        // Create empty, restrict, then fill: the content is never present in a wider-readable file.
        if (!tmp.createNewFile()) throw IOException("Cannot create the ADB key file")
        tmp.setReadable(false, false)
        tmp.setWritable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(true, true)
        FileOutputStream(tmp).use {
            it.write(bytes)
            it.flush()
            it.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("Cannot store the ADB key file")
        }
    }

    companion object {
        const val KEY_FILE = "adbkey.pk8"
        const val CERT_FILE = "adbkey.crt"
        private const val KEY_BITS = 2048
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val VALID_DAYS = 365L * 30

        private val locks = ConcurrentHashMap<String, Any>()

        private fun lockFor(dir: File): Any = locks.computeIfAbsent(dir.absoluteFile.normalize().path) { Any() }

        /**
         * The original key store of this app, under `noBackupFilesDir/adb`. It is the watch's identity
         * (and the phone's until it moves to its own, see [AdbIdentityRegistry]).
         */
        fun forContext(context: Context): AdbKeyStore =
            AdbKeyStore(File(context.applicationContext.noBackupFilesDir, AdbIdentityRegistry.LEGACY_DIR))
    }
}

/** What an [AdbKeyStore] holds on disk. */
enum class KeyStatus { Missing, Ready, Unreadable }

/**
 * The ADB RSA public key format (`struct RSAPublicKey` in AOSP `libcrypto_utils/android_pubkey.cpp`):
 * little-endian modulus size in words, n0inv = -1/n mod 2^32, the modulus, R^2 mod n (R = 2^2048) and
 * the exponent, 524 bytes. Only used to compute the fingerprint Android displays; plain BigInteger
 * arithmetic, no cryptography.
 */
internal object AdbPublicKeyEncoding {
    private const val MODULUS_BYTES = 256
    const val SIZE = 4 + 4 + MODULUS_BYTES + MODULUS_BYTES + 4

    fun encode(key: RSAPublicKey): ByteArray {
        val n = key.modulus
        require(n.bitLength() <= MODULUS_BYTES * 8) { "Only RSA keys up to 2048 bits are supported" }
        require(key.publicExponent.bitLength() <= 32) { "Unsupported RSA exponent" }
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = n.mod(r32).modInverse(r32).negate().mod(r32)
        val rr = BigInteger.ONE.shiftLeft(MODULUS_BYTES * 8 * 2).mod(n)
        val buf = java.nio.ByteBuffer.allocate(SIZE).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.putInt(MODULUS_BYTES / 4)
        buf.putInt(n0inv.toInt())
        buf.put(littleEndian(n))
        buf.put(littleEndian(rr))
        buf.putInt(key.publicExponent.toInt())
        return buf.array()
    }

    private fun littleEndian(value: BigInteger): ByteArray {
        val bigEndian = value.toByteArray()
        return ByteArray(MODULUS_BYTES) { i -> bigEndian.getOrElse(bigEndian.size - 1 - i) { 0 } }
    }
}
