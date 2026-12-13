package io.openshm.patcher.ui.screens.selftest

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import io.openshm.patcher.adb.BridgeLinkCommands
import io.openshm.patcher.adb.ShellResult
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.PrefsSetupJournal
import io.openshm.patcher.data.signingKeyStore
import io.openshm.patcher.device.AdbPurpose
import io.openshm.patcher.device.WatchClientSource
import io.openshm.patcher.device.WatchLink
import io.openshm.patcher.ui.screens.install.PhoneBridgeLink
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/* The real implementations behind the self-test's interfaces. Thin: the decisions are in SelfTestRunner. */

private fun hex(digest: ByteArray) = digest.joinToString("") { "%02x".format(it) }

class AndroidPackageInspector(context: Context) : PackageInspector {
    private val pm: PackageManager = context.applicationContext.packageManager

    @Suppress("DEPRECATION")
    override fun inspect(pkg: String): InstalledPackage? = try {
        val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val signers = info.signingInfo?.apkContentsSigners.orEmpty()
            .map { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }.toSet()
        InstalledPackage(info.versionName, signers, info.applicationInfo?.sourceDir, info.longVersionCode, info.lastUpdateTime)
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    @Suppress("DEPRECATION")
    override fun candidatePackages(): List<String> = try {
        val listeners = pm.queryIntentServices(Intent("android.service.notification.NotificationListenerService"), 0)
            .mapNotNull { it.serviceInfo?.packageName }
        val launchers = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .mapNotNull { it.activityInfo?.packageName }
        (listeners + launchers).distinct()
    } catch (e: RuntimeException) {
        emptyList()
    }
}

class FileSha256 : FileHasher {
    override fun sha256(path: String): String? = try {
        val digest = MessageDigest.getInstance("SHA-256")
        File(path).inputStream().use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        hex(digest.digest())
    } catch (e: IOException) {
        null
    } catch (e: SecurityException) {
        null
    }

    private companion object {
        const val BUFFER = 64 * 1024
    }
}

/** Reads the bridge's status provider (`StatusProvider`): one row, allowed for this app's certificate. */
class ContentResolverBridgeStatus(context: Context) : BridgeStatusSource {
    private val resolver = context.applicationContext.contentResolver

    override fun query(authority: String): BridgeStatus = try {
        val cursor = resolver.query(Uri.parse("content://$authority/status"), null, null, null, null)
        if (cursor == null) {
            BridgeStatus.ProviderMissing
        } else {
            cursor.use { c ->
                if (!c.moveToFirst()) {
                    BridgeStatus.ProviderMissing
                } else {
                    fun flag(name: String) = c.getColumnIndex(name).let { it >= 0 && c.getInt(it) != 0 }
                    fun int(name: String, default: Int) = c.getColumnIndex(name).let { if (it >= 0) c.getInt(it) else default }
                    fun text(name: String) = c.getColumnIndex(name).let { if (it >= 0) c.getString(it).orEmpty() else "" }
                    BridgeStatus.Reading(
                        flag("service_running"), flag("link_up"), flag("hello"),
                        proto = int("proto", 1), linkProto = int("link_proto", 0), auth = text("auth"),
                        update = text("update"), peerApp = int("peer_app", -1),
                        idSpki = text("id_spki").takeIf { BridgeLinkCommands.isKey(it) }.orEmpty(),
                        idFp = text("id_fp").takeIf { BridgeLinkCommands.isFingerprint(it) }.orEmpty(),
                        peerFp = text("peer_fp").takeIf { BridgeLinkCommands.isFingerprint(it) }.orEmpty(),
                        transport = text("transport"),
                    )
                }
            }
        }
    } catch (e: SecurityException) {
        BridgeStatus.Denied
    } catch (e: IllegalArgumentException) {
        BridgeStatus.ProviderMissing // "Unknown URL": no such provider
    }
}

/**
 * The phone bridge over its status provider: the status row, and the provisioning calls
 * (`associate` / `revoke`), which the bridge only answers for this app's certificate.
 *
 * Before anything is read or sent, the provider must belong to [expectedPackage] and that package
 * must be signed with one of [trustedCerts] (SHA-256 of the certificate): an app that took the
 * authority while the real bridge was not installed is refused ([untrustedReason]).
 */
class ContentResolverPhoneBridge(
    context: Context,
    private val authority: String,
    private val expectedPackage: String?,
    private val trustedCerts: () -> Set<String>,
) : PhoneBridgeLink {
    private val app = context.applicationContext
    private val statusSource = ContentResolverBridgeStatus(app)

    override fun untrustedReason(): String? {
        val owner = try {
            app.packageManager.resolveContentProvider(authority, 0)?.packageName
        } catch (e: RuntimeException) {
            null
        }
        val signed = owner != null && owner == expectedPackage && trustedCerts().any { cert ->
            try {
                app.packageManager.hasSigningCertificate(owner, hexToBytes(cert), PackageManager.CERT_INPUT_SHA256)
            } catch (e: RuntimeException) {
                false
            }
        }
        return phoneBridgeTrust(owner, expectedPackage, signed)
    }

    override fun status(): BridgeStatus = if (untrustedReason() != null) BridgeStatus.Denied else statusSource.query(authority)

    override fun call(method: String, arg: String?): Map<String, String>? {
        if (untrustedReason() != null) return null
        return try {
            val bundle = app.contentResolver.call(Uri.parse("content://$authority"), method, arg, null)
            bundle?.keySet()?.associateWith { bundle.getString(it).orEmpty() }
        } catch (e: SecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null // no such provider, or an old bridge without the method
        }
    }

    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }

    companion object {
        /**
         * The phone bridge behind [authority] (`<prefix>` + the catalogue's status authority), with the
         * certificates it may be signed with: the user's signing key and the one recorded when the
         * setup installed it.
         */
        fun forAuthority(context: Context, authority: String): ContentResolverPhoneBridge {
            val out = AppCatalogue.current.outputs.firstOrNull { o ->
                o.device == Device.Phone && o.statusAuthority != null && authority.endsWith(o.statusAuthority.removePrefix(PREFIX_TOKEN))
            }
            val prefix = out?.statusAuthority?.removePrefix(PREFIX_TOKEN)?.let { authority.removeSuffix(it) }
            val pkg = if (out != null && prefix != null && out.packageTemplate.startsWith(PREFIX_TOKEN)) out.packageName(prefix) else null
            val app = context.applicationContext
            return ContentResolverPhoneBridge(app, authority, pkg) {
                setOfNotNull(
                    signingCertificateOrNull(app),
                    pkg?.let { PrefsSetupJournal.get(app).read().signer(Device.Phone, it)?.sha256 },
                )
            }
        }

        private const val PREFIX_TOKEN = "\${PKG_PREFIX}"
    }
}

/** Why the provider owner is not the trusted phone bridge, or null when it is. Pure, for tests. */
internal fun phoneBridgeTrust(owner: String?, expectedPackage: String?, signedByUs: Boolean): String? = when {
    expectedPackage == null -> "unknown bridge package"
    owner == null -> "no provider"
    owner != expectedPackage -> "the authority belongs to another app"
    !signedByUs -> "not signed with this setup's key"
    else -> null
}

/**
 * The watch over the shared [WatchLink], under [lease] (the self-test's; release it when the run ends).
 * Not paired, or not reachable, is simply "not connected".
 */
class LinkWatchShell(
    private val link: WatchLink,
    private val lease: WatchClientSource = link.holder(AdbPurpose.SelfTest),
) : WatchShell {
    override suspend fun connect(): Boolean {
        if (link.rememberedHost == null) return false
        return try {
            lease.client()
            true
        } catch (e: IOException) {
            false
        }
    }

    override suspend fun run(command: String): ShellResult = lease.client().shell(command)
}

/** The certificate digest of the user's signing key, or null when there is no key or it cannot be read. */
fun signingCertificateOrNull(context: Context): String? = try {
    signingKeyStore(context).takeIf { it.exists() }?.certificateSha256()
} catch (e: Exception) {
    null // keystore or file trouble: the row reports that the key could not be read
}
