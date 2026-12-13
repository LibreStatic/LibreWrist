package io.openshm.patcher.device.logs

/**
 * Hides personal details in exported log lines, on by default in the export review. Replaced:
 * - the user's package prefix (a stable identifier of their builds) by `<prefix>`;
 * - certificate or key fingerprints (16+ colon-separated hex pairs) by `<fingerprint>`;
 * - MAC addresses by `xx:xx:xx:xx:xx:NN` (the last octet stays, to tell two devices apart);
 * - IPv4 and IPv6 addresses by `<ip>`;
 * - e-mail addresses (Google account names included) by `<email>`;
 * - serial numbers (`ro.serialno`, `serial=...`, the serial in `adb-<serial>-...` service names) by `<serial>`;
 * - values of codes, PINs, passwords and tokens by `<redacted>`;
 * - notification titles and texts (`android.title=...`, `title=...`, `text=...`) by `<text>`;
 * - long hex or base64 strings (32+ characters with letters and digits) by `<token>`;
 * - Bluetooth device names (often the owner's name, e.g. "Ana's Galaxy S24") in the bridge's link and status
 *   lines (`connecting <name>`, `linked (<name>, secure)`, `ready with <name>`, `TLS with <name>`,
 *   `RFCOMM <name> (legacy)`, `rfcomm: <name>: <error>`, `debug bt: <name> tipo=`) by `<device>`.
 * The device model, the Android version, timestamps, pids and tags stay: they are what makes a log useful.
 * Pure and line based, so the export can stream through it.
 */
class LogRedactor(prefix: String?) {
    private val prefix = prefix?.trim()?.takeIf { it.length >= MIN_PREFIX }

    fun redact(line: String): String {
        var s = line
        prefix?.let { s = s.replace(it, "<prefix>") }
        for (pattern in DEVICE_NAME) s = pattern.replace(s) { it.groupValues[1] + "<device>" }
        // The open-ended rules only in the bridge's own lines, so other apps' "connecting ..." lines stay readable.
        if (BRIDGE_TAG in s) for (pattern in BRIDGE_DEVICE_NAME) s = pattern.replace(s) { it.groupValues[1] + "<device>" }
        s = NOTIFICATION_TEXT.replace(s) { "${it.groupValues[1]}${it.groupValues[2]}<text>" }
        s = EMAIL.replace(s, "<email>")
        s = FINGERPRINT.replace(s, "<fingerprint>")
        s = MAC.replace(s) { "xx:xx:xx:xx:xx:" + it.value.takeLast(2) }
        s = IPV4.replace(s, "<ip>")
        s = IPV6.replace(s) { if (looksLikeIpv6(it.value)) "<ip>" else it.value }
        s = SERIAL_KEY.replace(s) { "${it.groupValues[1]}${it.groupValues[2]}<serial>" }
        s = ADB_SERVICE.replace(s, "adb-<serial>-")
        s = SECRET_KEY.replace(s) { "${it.groupValues[1]}${it.groupValues[2]}<redacted>" }
        s = TOKEN.replace(s) { if (it.value.any(Char::isDigit) && it.value.any(Char::isLetter)) "<token>" else it.value }
        return s
    }

    private fun looksLikeIpv6(candidate: String): Boolean {
        val colons = candidate.count { it == ':' }
        return candidate.any { it.isLetterOrDigit() } && (candidate.contains("::") || colons == 7)
    }

    companion object {
        private const val MIN_PREFIX = 3
        private const val HEX = "[0-9A-Fa-f]"

        private val EMAIL = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
        private val FINGERPRINT = Regex("""(?<![0-9A-Fa-f:])(?:$HEX{2}:){15,}$HEX{2}(?![0-9A-Fa-f:])""")
        private val MAC = Regex("""(?<![0-9A-Fa-f:-])(?:$HEX{2}[:-]){5}$HEX{2}(?![0-9A-Fa-f:-])""")
        private const val OCTET = "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"
        private val IPV4 = Regex("""(?<![\d.])$OCTET(?:\.$OCTET){3}(?![\d.]*\d)""")
        private val IPV6 = Regex("""(?<![0-9A-Za-z:])(?:$HEX{0,4}:){2,7}$HEX{0,4}(?![0-9A-Za-z:])""")
        private val SERIAL_KEY = Regex("""(?i)\b(ro\.serialno|ro\.boot\.serialno|serialno|serial_?number|serial)(\s*[=:]\s*)[A-Za-z0-9]{4,}""")
        private val ADB_SERVICE = Regex("""\badb-[A-Za-z0-9]{6,}-""")
        private val SECRET_KEY = Regex("""(?i)\b(pairing ?code|code|pin|otp|password|passwd|secret|token|auth)(\s*[=:]?\s*)(?=\S*\d)[A-Za-z0-9_+/=-]{4,}""")
        private val NOTIFICATION_TEXT = Regex(
            """(?i)\b(android\.(?:title|text|bigText|subText|summaryText|infoText|conversationTitle)|tickerText|title|text)(\s*[=:]\s*)(?!<text>)[^,}\]]+""",
        )
        /** Transports the bridge names in its status (`BridgeLink`): the name ends before one of them. */
        private const val TRANSPORT = "(?:legacy|secure|insecure)"

        /** Group 1 is the context kept; the name follows it (watch `RfcommLink`, phone `RfcommServer`, `CommsDebugReceiver`). */
        private val DEVICE_NAME = listOf(
            Regex("""(\bconnecting )(?!to\b)(?!<device>).+?(?= \($TRANSPORT)"""),
            Regex("""(\blinked \()(?!<device>).+(?=, $TRANSPORT\))"""),
            Regex("""(\bready with )(?!<device>).+?(?= \($TRANSPORT)"""),
            Regex("""(\bTLS with )(?!<device>).+?(?= \($TRANSPORT )"""),
            Regex("""(\bRFCOMM )(?!<device>).+?(?= \($TRANSPORT\))"""),
            Regex("""(\bdebug bt: )(?!<device>).+?(?= tipo=)"""),
        )

        /** Every bridge tag starts with this (`SHMBridge`, `SHMBridgeComms`, `SHMBridgeAlarm`). */
        private const val BRIDGE_TAG = "SHMBridge"

        /** The bridge's open-ended name rules; its fixed `rfcomm:` diagnostics (no name in them) are kept. */
        private val BRIDGE_DEVICE_NAME = listOf(
            Regex("""(\bconnecting )(?!to\b)(?!<device>).+?(?=,|;|$)"""),
            Regex(
                """(\brfcomm: )(?!TLS with |ready with |identity unavailable|no BT manager|session|phone |<device>)""" +
                    """.+?(?=: (?:no bridge service|TLS |[\w.$]*(?:Exception|Error)))""",
            ),
        )
        private val TOKEN = Regex("""(?<![A-Za-z0-9+/_-])[A-Za-z0-9+/_-]{32,}={0,2}""")
    }
}
