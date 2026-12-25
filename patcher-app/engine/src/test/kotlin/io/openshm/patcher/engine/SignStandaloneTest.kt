package io.openshm.patcher.engine

import com.android.apksig.ApkVerifier
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SignStandaloneTest {
    @get:Rule val folder = TemporaryFolder()

    private fun key(): SigningKey {
        val ks = File(folder.root, "k.p12")
        val p = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "k", "-keyalg", "RSA",
            "-keysize", "2048", "-validity", "30", "-dname", "CN=test", "-keystore", ks.path, "-storetype", "PKCS12",
            "-storepass", "changeit", "-keypass", "changeit",
        ).redirectErrorStream(true).start()
        p.inputStream.readBytes()
        assertEquals(0, p.waitFor())
        return SigningKey.fromKeyStore(ks, "changeit".toCharArray())
    }

    /** The offset of a stored entry's data, from its local file header. */
    private fun dataOffset(apk: File, name: String): Long = RandomAccessFile(apk, "r").use { raf ->
        val bytes = ByteArray(raf.length().toInt()).also { raf.readFully(it) }
        val wanted = name.toByteArray()
        fun u16(at: Int) = (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)
        val header = (0..bytes.size - 30 - wanted.size).first { i ->
            bytes[i] == 'P'.code.toByte() && bytes[i + 1] == 'K'.code.toByte() && bytes[i + 2] == 3.toByte() && bytes[i + 3] == 4.toByte() &&
                u16(i + 26) == wanted.size && bytes.copyOfRange(i + 30, i + 30 + wanted.size).contentEquals(wanted)
        }
        (header + 30 + u16(header + 26) + u16(header + 28)).toLong()
    }

    @Test
    fun `the signed output verifies and a stored resources table is aligned`() {
        val manifest = AndroidManifestBlock.empty().apply {
            packageName = "io.openshm.helper"
            minSdkVersion = 30
            getOrCreateApplicationElement()
            refresh()
        }.bytes
        val unsigned = File(folder.root, "unsigned.apk")
        ZipWriter(FileOutputStream(unsigned)).use { z ->
            z.addBytes("AndroidManifest.xml", manifest, stored = false)
            // Deliberately unaligned: an odd-sized entry before an unaligned stored table.
            z.addBytes("x", ByteArray(1), stored = true)
            z.addBytes("resources.arsc", ByteArray(64), stored = true, align = 1)
            z.finish()
        }
        assertTrue(dataOffset(unsigned, "resources.arsc") % 4 != 0L)

        val out = File(folder.root, "signed.apk")
        val key = key()
        Patcher.signStandalone(unsigned, out, key, minSdk = 30)

        val verified = ApkVerifier.Builder(out).build().verify()
        assertTrue(verified.errors.joinToString(), verified.isVerified)
        assertEquals(key.certificates.first(), verified.signerCertificates.single())
        assertEquals(0L, dataOffset(out, "resources.arsc") % 4)
        assertEquals(listOf("signed.apk"), folder.root.list()!!.filter { it.startsWith("signed") })
    }
}
