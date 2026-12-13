package io.openshm.patcher.adb

/**
 * The watch bridge's link facts (its `LinkInfoProvider` row). A bridge without the protocol 2
 * columns reads as [proto] 1, which means it must be updated before it can be linked securely.
 *
 * [auth] is one of `unassociated`, `legacy`, `associated`, `ok`, `peer_mismatch`,
 * `handshake_failed` ("" on a protocol 1 bridge); [idSpki] is the bridge's public identity key
 * (base64url, P-256 SPKI) and [idFp] / [peerFp] the SHA-256 fingerprints of its own and its pinned
 * key.
 */
data class BridgeLinkInfo(
    val proto: Int = 1,
    val linkProto: Int = 0,
    val auth: String = "",
    val update: String = "",
    val peerApp: Int = -1,
    val idSpki: String = "",
    val idFp: String = "",
    val peerFp: String = "",
    val transport: String = "",
)

/** A bridge's public identity key (base64url P-256 SPKI) and its SHA-256 fingerprint, checked to match. */
data class BridgeIdentity(val spki: String, val fp: String)

/**
 * The `adb shell` commands that provision the watch bridge's link to the phone bridge (only public
 * keys move) and the parser of its link facts. Pure functions; every value is validated and never
 * quoted: package names and base64url keys are shell-safe by construction.
 */
object BridgeLinkCommands {
    /** A P-256 SPKI (91 bytes) as base64url without padding. */
    private val KEY = Regex("[A-Za-z0-9_-]{122}")
    private val FINGERPRINT = Regex("[0-9a-f]{64}")
    private val COLUMNS = listOf(
        "phone_mac", "companion", "status", "proto", "link_proto", "auth", "update", "peer_app",
        "id_spki", "id_fp", "peer_fp", "transport",
    )

    fun isKey(value: String): Boolean = KEY.matches(value)

    fun isFingerprint(value: String): Boolean = FINGERPRINT.matches(value)

    /** SHA-256 (lowercase hex) of the SPKI in [key], or null when [key] is not a bridge key. */
    fun fingerprintOf(key: String): String? {
        if (!isKey(key)) return null
        val der = try {
            java.util.Base64.getUrlDecoder().decode(key)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return java.security.MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
    }

    /** True when [fp] is the fingerprint of [key] (both well formed). */
    fun matches(key: String, fp: String): Boolean = isFingerprint(fp) && fingerprintOf(key) == fp

    private fun requireKey(value: String): String {
        require(isKey(value)) { "Not a bridge identity key" }
        return value
    }

    private fun uri(pkg: String) = "content://${Names.requirePackage(pkg)}.link"

    /** Pins the phone bridge's key [phoneKey] on the watch bridge [pkg] (shell-only provider call). */
    fun associateCommand(pkg: String, phoneKey: String): String =
        "content call --uri ${uri(pkg)} --method associate --arg ${requireKey(phoneKey)}"

    /** Makes the watch bridge [pkg] forget its phone (it stops linking until associated again). */
    fun revokeCommand(pkg: String): String = "content call --uri ${uri(pkg)} --method revoke"

    /** Asks the watch bridge [pkg] for its own key (a result bundle with no free text in it). */
    fun identityCommand(pkg: String): String = "content call --uri ${uri(pkg)} --method identity"

    /**
     * The identity in an `identity` call's output (`Result: Bundle[{ok=true, id_spki=..., id_fp=...}]`),
     * or null unless it is one well-formed bundle with exactly one key and one fingerprint, and the
     * fingerprint is the key's SHA-256.
     */
    fun parseIdentity(stdout: String): BridgeIdentity? {
        val bundles = Regex("Bundle\\[\\{([^\\[\\]{}]*)\\}\\]").findAll(stdout).toList()
        if (bundles.size != 1) return null
        val body = bundles.single().groupValues[1]
        val entries = body.split(", ")
        fun only(name: String): String? = entries.filter { it.startsWith("$name=") }.singleOrNull()?.substringAfter('=')
        if (only("ok") != "true") return null
        val spki = only("id_spki") ?: return null
        val fp = only("id_fp") ?: return null
        return if (matches(spki, fp)) BridgeIdentity(spki, fp) else null
    }

    /**
     * The link facts in a `content query` output, or null when there is no single row (provider
     * missing) or the row is ambiguous. Values may contain ", " (the free-text `status`, which
     * protocol 2 bridges put last and keep free of `=`), so a value runs until the next known column.
     * A column name that appears twice means the free text imitates columns: the row is refused
     * rather than guessed. The identity key is not taken from here for pinning: see [parseIdentity].
     */
    fun parseLinkInfo(stdout: String): BridgeLinkInfo? {
        val rows = stdout.lineSequence().filter { it.trimStart().startsWith("Row:") }.toList()
        if (rows.size != 1) return null
        val line = rows.single()
        val found = COLUMNS.map { name -> name to Regex("(?:^|[\\s,])${Regex.escape(name)}=").findAll(line).toList() }
        if (found.any { it.second.size > 1 }) return null
        val starts = found.mapNotNull { (name, matches) ->
            matches.singleOrNull()?.let { m -> name to (m.range.last + 1) }
        }.sortedBy { it.second }
        val values = HashMap<String, String>()
        starts.forEachIndexed { i, (name, start) ->
            // the next column's "<name>=" ends where its value starts; the separator before it is trimmed
            val end = if (i + 1 < starts.size) starts[i + 1].second - starts[i + 1].first.length - 1 else line.length
            values[name] = line.substring(start, maxOf(start, end)).trim().trimEnd(',').trim()
        }
        fun int(name: String, default: Int) = values[name]?.toIntOrNull() ?: default
        fun text(name: String) = values[name]?.takeIf { it != "NULL" }.orEmpty()
        val key = text("id_spki").takeIf { isKey(it) }.orEmpty()
        return BridgeLinkInfo(
            proto = int("proto", 1),
            linkProto = int("link_proto", 0),
            auth = text("auth"),
            update = text("update"),
            peerApp = int("peer_app", -1),
            idSpki = key,
            idFp = text("id_fp").takeIf { isFingerprint(it) }.orEmpty(),
            peerFp = text("peer_fp").takeIf { isFingerprint(it) }.orEmpty(),
            transport = text("transport"),
        )
    }

    /** True when a `content call` printed a result bundle with `ok=true`. */
    fun callSucceeded(stdout: String): Boolean = Regex("\\bok=true\\b").containsMatchIn(stdout)
}
