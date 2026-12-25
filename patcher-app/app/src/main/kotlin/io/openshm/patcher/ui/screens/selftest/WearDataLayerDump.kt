package io.openshm.patcher.ui.screens.selftest

/**
 * What the self-test reads from `dumpsys activity service com.google.android.gms/.wearable.service.WearableService`
 * (Google Play services' Wear Data Layer), on the phone and on the watch. Plain code, no Android imports.
 *
 * The dump lists other apps too: it is parsed in memory, never logged, stored or put in a report, and only
 * the facts about one package leave this file (see [classifyWearDataLayer]).
 */
internal const val WEAR_DUMP_COMMAND = "dumpsys activity service com.google.android.gms/.wearable.service.WearableService"

/**
 * Phones sold in mainland China have no Google Play services: the Wear Data Layer is hosted by the Wear OS China
 * companion app instead. A package name as component spec dumps every service of that package.
 */
internal const val WEAR_DUMP_COMMAND_CN = "dumpsys activity service com.google.android.wearable.app.cn"

/** Google Play services' package, the one whose entry in a node's denylist drops that node's capability data. */
internal const val GMS_PACKAGE = "com.google.android.gms"

/** A row of the node service's "Reachable Nodes" table. */
internal data class WearNode(val id: String, val name: String, val isWatch: Boolean)

/** One node's entry in an app's capability block: its `+` capabilities only. */
internal data class WearCapabilityNode(
    val nodeId: String,
    val local: Boolean,
    val unreachable: Boolean,
    val isWatch: Boolean,
    val capabilities: Set<String>,
)

/** An app's capability block. [packageField] is the plain package name or `<hidden#XXXXXXXX>`. */
internal data class WearAppBlock(val packageField: String, val certSha1: String, val nodes: List<WearCapabilityNode>)

internal data class WearDataLayerDump(
    val reachable: List<WearNode>,
    val apps: List<WearAppBlock>,
    /** Node id to the package fields of the apps whose data from that node is held back. */
    val denylist: Map<String, List<String>>,
    /**
     * The node ids whose trusted-peers data this device has processed, as printed: the ids run together without a
     * separator, so test one with `contains`. Null when the dump has no such section (it is then unknown).
     */
    val processedNodes: String? = null,
) {
    /** Nothing at all could be read: the command failed or its output is not this service's dump. */
    val isEmpty: Boolean get() = reachable.isEmpty() && apps.isEmpty() && denylist.isEmpty()

    /** The capability entries of [pkg] across every signer's block. */
    fun entriesOf(pkg: String): List<WearCapabilityNode> =
        apps.filter { matchesWearPackage(it.packageField, pkg) }.flatMap { it.nodes }

    companion object {
        val EMPTY = WearDataLayerDump(emptyList(), emptyList(), emptyMap())
    }
}

/** True when [field] (a plain package name or `<hidden#hash>`) names [pkg]; the hash is `Integer.toHexString(pkg.hashCode())`. */
internal fun matchesWearPackage(field: String, pkg: String): Boolean {
    val f = field.trim()
    if (f == pkg) return true
    val hidden = f.removePrefix("<").removeSuffix(">")
    return hidden.startsWith("hidden#") && hidden.removePrefix("hidden#").equals(Integer.toHexString(pkg.hashCode()), ignoreCase = true)
}

private val nodeRow = Regex("""^\s*(.+?)\s*:\s*(\S+)\s*:\s*(\d+)\s*:\s*(true|false)\s*:\s*(true|false)\s*$""")
private val appLine = Regex("""^\s*App <(.+), ([0-9a-fA-F]+)>:\s*$""")
private val nodeLine = Regex("""^\s*Node (\S+) "(.*)" \((.*)\):\s*$""")
private val capabilityLine = Regex("""^\s*([+-])\s*(\S+)\s*$""")
private val appKey = Regex("""AppKey\[([^,\]]+),""")

/** Parses [output]; sections that are missing or in an unknown shape give empty results, and it never throws. */
internal fun parseWearDataLayerDump(output: String): WearDataLayerDump = try {
    parse(output)
} catch (e: RuntimeException) {
    WearDataLayerDump.EMPTY
}

private fun parse(output: String): WearDataLayerDump {
    val lines = output.lines()
    val reachable = ArrayList<WearNode>()
    val apps = ArrayList<WearAppBlock>()
    var denylist: Map<String, List<String>> = emptyMap()
    var processedNodes: String? = null

    var inTable = false
    var currentApp: Pair<String, String>? = null
    var currentNodes = ArrayList<WearCapabilityNode>()
    var node: WearCapabilityNode? = null

    fun closeNode() {
        node?.let { currentNodes += it }
        node = null
    }

    fun closeApp() {
        closeNode()
        currentApp?.let { (field, cert) -> apps += WearAppBlock(field, cert, currentNodes) }
        currentApp = null
        currentNodes = ArrayList()
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        i++
        val trimmed = line.trim()
        if (trimmed.startsWith(PROCESSED_NODES_HEADER)) {
            inTable = false
            closeApp()
            processedNodesAt(lines, i)?.let { processedNodes = it }
            continue
        }
        if (trimmed.startsWith("Reachable Nodes:")) {
            inTable = true
            continue
        }
        if (inTable) {
            val row = nodeRow.matchEntire(line)
            if (row != null) {
                val (name, id, _, _, isWatch) = row.destructured
                reachable += WearNode(id, name, isWatch == "true")
                continue
            }
            // The header row ("name : id : hops : ...") and blank lines belong to the table; anything else ends it.
            if (trimmed.isNotEmpty() && !trimmed.startsWith("name")) inTable = false else continue
        }
        if (trimmed.startsWith("Denylist filter")) {
            closeApp()
            while (i < lines.size && lines[i].isBlank()) i++
            if (i < lines.size && lines[i].trim().startsWith("{")) denylist = parseDenylist(lines[i].trim())
            continue
        }
        val appMatch = appLine.matchEntire(line)
        if (appMatch != null) {
            closeApp()
            currentApp = appMatch.groupValues[1] to appMatch.groupValues[2].lowercase()
            continue
        }
        if (currentApp == null) continue
        val nodeMatch = nodeLine.matchEntire(line)
        if (nodeMatch != null) {
            closeNode()
            val flags = nodeMatch.groupValues[3]
            node = WearCapabilityNode(
                nodeId = nodeMatch.groupValues[1],
                local = Regex("""\blocal\b""").containsMatchIn(flags),
                unreachable = flags.contains("unreachable"),
                isWatch = flags.contains("isWatch: true"),
                capabilities = emptySet(),
            )
            continue
        }
        val cap = capabilityLine.matchEntire(line)
        val open = node
        if (cap != null && open != null) {
            if (cap.groupValues[1] == "+") node = open.copy(capabilities = open.capabilities + cap.groupValues[2])
            continue
        }
        // Anything else is not part of the block: it ends.
        if (trimmed.isNotEmpty()) closeApp()
    }
    closeApp()
    return WearDataLayerDump(reachable, apps, denylist, processedNodes)
}

private const val PROCESSED_NODES_HEADER = "Nodes with trusted peers data processed:"

/**
 * The text from line [start] up to the first `=` run, which Google Play services prints right after the last node id
 * (with no line break when there is at least one). Null when no `=` run follows, as the shape is then unknown.
 */
private fun processedNodesAt(lines: List<String>, start: Int): String? {
    val ids = StringBuilder()
    for (i in start until lines.size) {
        val line = lines[i]
        val end = line.indexOf('=')
        if (end >= 0) return ids.append(line.substring(0, end).trim()).toString()
        ids.append(line.trim())
    }
    return null
}

/** `{nodeId=[AppKey[pkg,sha], ...], nodeId2=[...]}` (one line); entries that do not parse are skipped. */
private fun parseDenylist(text: String): Map<String, List<String>> {
    val result = LinkedHashMap<String, List<String>>()
    var i = 0
    while (i < text.length) {
        val eq = text.indexOf("=[", i)
        if (eq < 0) break
        val idStart = maxOf(text.lastIndexOf('{', eq), text.lastIndexOf(',', eq), text.lastIndexOf(' ', eq)) + 1
        val id = text.substring(idStart, eq).trim()
        var depth = 1
        var j = eq + 2
        while (j < text.length && depth > 0) {
            when (text[j]) {
                '[' -> depth++
                ']' -> depth--
            }
            j++
        }
        val body = text.substring(eq + 2, maxOf(eq + 2, j - 1))
        if (id.isNotEmpty()) result[id] = appKey.findAll(body).map { it.groupValues[1].trim() }.toList()
        i = j
    }
    return result
}

/**
 * Reads the phone's Wear Data Layer dump through [shell] (output of one command, or null when no command could be
 * run). Tries Google Play services first, then Wear OS China when the first dump shows no watch: a China phone can
 * have an idle Google Play services next to the Wear OS China app that holds the watch. Prefers a dump that shows a
 * watch, then one that parses, else the first raw output (so a phone without either service is told apart from one
 * that cannot be read); null only when [shell] gave nothing for the first command.
 */
internal suspend fun readWearDumpWithFallback(shell: suspend (String) -> String?): PhoneWearDump? {
    val first = shell(WEAR_DUMP_COMMAND) ?: return null
    val firstDump = parseWearDataLayerDump(first)
    if (firstDump.showsWatch()) return PhoneWearDump(first, fromWearOsChina = false)
    val cn = shell(WEAR_DUMP_COMMAND_CN) ?: return PhoneWearDump(first, fromWearOsChina = false)
    val cnDump = parseWearDataLayerDump(cn)
    return when {
        cnDump.showsWatch() -> PhoneWearDump(cn, fromWearOsChina = true)
        !firstDump.isEmpty -> PhoneWearDump(first, fromWearOsChina = false)
        !cnDump.isEmpty -> PhoneWearDump(cn, fromWearOsChina = true)
        else -> PhoneWearDump(first, fromWearOsChina = false)
    }
}

/** The phone's dump chosen by [readWearDumpWithFallback] and which host it came from (Wear OS China, not Google Play services). */
internal data class PhoneWearDump(val text: String, val fromWearOsChina: Boolean)

/** Why this phone's own Wireless debugging gave no dump to the self-test, which never asks the user for anything. */
internal enum class PhoneAdbMiss {
    /** Wireless debugging (or Developer options) is off. */
    WirelessDebuggingOff,

    /** Wireless debugging is on, but LibreWrist has no pairing with it that still connects. */
    NotPaired,

    /** Anything else: blocked by a policy, another attempt under way, an error or a timeout. */
    Other,
}

/**
 * Why an attempt that stopped to ask for pairing missed, from this phone's settings: off only when a setting
 * says so (an unreadable one never claims it), and [PhoneAdbMiss.Other] when a policy blocks debugging. With
 * Wireless debugging on, [trusted] (this phone already trusts the app's key) means the reconnect failed for
 * another reason, such as a timeout, so only an untrusted key counts as [PhoneAdbMiss.NotPaired].
 */
internal fun pairingMiss(state: io.openshm.patcher.device.DebugSetupState, trusted: Boolean): PhoneAdbMiss = when {
    state.debuggingBlocked == true -> PhoneAdbMiss.Other
    state.developerOptions == false || state.adbWifi == false -> PhoneAdbMiss.WirelessDebuggingOff
    trusted -> PhoneAdbMiss.Other
    else -> PhoneAdbMiss.NotPaired
}

/** The phone's dump for the self-test, or why there is none. */
internal sealed interface PhoneWearRead {
    data class Read(val dump: PhoneWearDump) : PhoneWearRead
    data class Missed(val reason: PhoneAdbMiss) : PhoneWearRead
}

/**
 * Runs one shell command for [readWearDumpWithFallback]: its output, or null when it failed with an I/O error
 * ([onFailure] gets the error, never the output). Cancellation still propagates.
 */
internal suspend fun safeWearShell(command: String, onFailure: (java.io.IOException) -> Unit, run: suspend (String) -> String): String? =
    try {
        run(command)
    } catch (e: java.io.IOException) {
        onFailure(e)
        null
    }

/** The ids of the watches this dump's device can reach: the node table's and the reachable remote capability nodes'. */
private fun WearDataLayerDump.reachableWatchIds(): Set<String> =
    (reachable.filter { it.isWatch }.map { it.id } +
        apps.flatMap { it.nodes }.filter { it.isWatch && !it.unreachable && !it.local }.map { it.nodeId }).toSet()

/**
 * The node ids a watch gives itself in its own dump, read through [shell] (null when a command gives nothing): from
 * Google Play services, else from Wear OS China. Empty when neither says.
 */
internal suspend fun readWatchNodeIds(shell: suspend (String) -> String?): Set<String> {
    for (command in listOf(WEAR_DUMP_COMMAND, WEAR_DUMP_COMMAND_CN)) {
        val nodes = shell(command)?.let(::parseWearDataLayerDump)?.apps.orEmpty().flatMap { it.nodes }
        val ids = nodes.filter { it.local && it.isWatch }.map { it.nodeId }.toSet()
        if (ids.isNotEmpty()) return ids
    }
    return emptySet()
}

private fun WearDataLayerDump.showsWatch(): Boolean = reachableWatchIds().isNotEmpty()

/** What the self-test makes of the two dumps for one package. */
internal enum class WearDataLayerVerdict {
    /** There is no phone dump: this phone's Wireless debugging could not be used. */
    PhoneUnavailable,

    /** The phone's commands ran but neither Google Play services nor Wear OS China expose a Wear Data Layer service. */
    NoWearService,

    /** The phone's Google Play services list no watch among the reachable nodes. */
    WatchNotSeen,

    /** The phone sees the watch's capabilities of the package. */
    Seen,

    /** The watch's data from the phone it was transferred from is still held back. */
    TransferPending,

    /** The watch's own Google Play services do not publish the package's capabilities. */
    WatchNotPublishing,

    /** The watch publishes them (or cannot be checked) but the phone does not receive them yet. */
    NotReceived,
}

/**
 * Classifies, for the package [pkg] that the phone and the watch app share: [phone] is the phone's dump (null
 * when it could not be read) and [watch] the watch's (null when the watch is unavailable). Capability names are
 * not looked at: at least one `+` entry is enough.
 */
internal fun classifyWearDataLayer(pkg: String, phone: WearDataLayerDump?, watch: WearDataLayerDump?): WearDataLayerVerdict {
    if (phone == null) return WearDataLayerVerdict.PhoneUnavailable
    if (phone.isEmpty) return WearDataLayerVerdict.NoWearService
    val entries = phone.entriesOf(pkg)
    val watchIds = phone.reachableWatchIds()
    if (watchIds.isEmpty()) return WearDataLayerVerdict.WatchNotSeen
    if (entries.any { it.isWatch && !it.unreachable && it.capabilities.isNotEmpty() }) return WearDataLayerVerdict.Seen
    if (watchIds.any { id -> phone.denylist[id].orEmpty().any { matchesWearPackage(it, GMS_PACKAGE) } }) return WearDataLayerVerdict.TransferPending
    val watchKnown = watch != null && !watch.isEmpty && watch.apps.isNotEmpty()
    if (watchKnown && watch!!.entriesOf(pkg).none { it.local && it.capabilities.isNotEmpty() }) return WearDataLayerVerdict.WatchNotPublishing
    return WearDataLayerVerdict.NotReceived
}

/** Whether the phone has processed the watch's trusted-peers data, without which settings sent to the watch are dropped. */
internal enum class WearTrustState {
    /** There is no phone dump: this phone's Wireless debugging could not be used. */
    PhoneUnavailable,

    /** Neither Google Play services nor Wear OS China expose a Wear Data Layer service. */
    NoWearService,

    /** The phone lists no watch among the reachable nodes. */
    WatchNotSeen,

    /** The watch over ADB does not say which node it is, so nothing the phone lists can be tied to it. */
    WatchUnidentified,

    /** The phone's dump has no processed-nodes section. */
    Unknown,

    Processed,
    Missing,
}

/**
 * Classifies [phone] (null when it could not be read). [watchNodes] is what [readWatchNodeIds] says about the watch
 * over ADB: only that watch is checked, as another one the phone sees says nothing about it. Without a watch over ADB
 * (null) no single watch is meant, and every watch the phone sees must be processed.
 */
internal fun classifyWearTrust(phone: WearDataLayerDump?, watchNodes: Set<String>?): WearTrustState {
    if (phone == null) return WearTrustState.PhoneUnavailable
    if (phone.isEmpty) return WearTrustState.NoWearService
    val watchIds = phone.reachableWatchIds()
    if (watchIds.isEmpty()) return WearTrustState.WatchNotSeen
    if (watchNodes != null && watchNodes.isEmpty()) return WearTrustState.WatchUnidentified
    val checked = watchNodes?.intersect(watchIds) ?: watchIds
    if (checked.isEmpty()) return WearTrustState.WatchNotSeen
    val processed = phone.processedNodes ?: return WearTrustState.Unknown
    return if (checked.all { it in processed }) WearTrustState.Processed else WearTrustState.Missing
}
