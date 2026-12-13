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

    /**
     * The link facts in a `content query` output, or null when there is no row (provider missing).
     * Values may contain ", " (the free-text `status`), so a value runs until the next known column.
     */
    fun parseLinkInfo(stdout: String): BridgeLinkInfo? {
        val line = stdout.lineSequence().firstOrNull { it.trimStart().startsWith("Row:") } ?: return null
        val starts = COLUMNS.mapNotNull { name ->
            Regex("(?:^|[\\s,])${Regex.escape(name)}=").find(line)?.let { m -> name to (m.range.last + 1) }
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
