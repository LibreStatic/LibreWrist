package io.openshm.patcher

import io.openshm.patcher.ui.screens.selftest.PhoneAdbMiss
import io.openshm.patcher.ui.screens.selftest.WEAR_DUMP_COMMAND
import io.openshm.patcher.ui.screens.selftest.WEAR_DUMP_COMMAND_CN
import io.openshm.patcher.ui.screens.selftest.WearDataLayerDump
import io.openshm.patcher.ui.screens.selftest.WearDataLayerVerdict
import io.openshm.patcher.ui.screens.selftest.WearTrustState
import io.openshm.patcher.ui.screens.selftest.classifyWearTrust
import io.openshm.patcher.ui.screens.selftest.classifyWearDataLayer
import io.openshm.patcher.ui.screens.selftest.matchesWearPackage
import io.openshm.patcher.ui.screens.selftest.pairingMiss
import io.openshm.patcher.ui.screens.selftest.parseWearDataLayerDump
import io.openshm.patcher.ui.screens.selftest.readWatchNodeIds
import io.openshm.patcher.ui.screens.selftest.readWearDumpWithFallback
import io.openshm.patcher.ui.screens.selftest.safeWearShell
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val PKG = "com.samsung.android.shealthmonitors"
private const val GMS_SHA = "38918a453d07199354f8b19af05ec6562ced5788"

/** Dumps shaped like the real ones; [watchCaps] is what the watch node lists under the app, [hidden] the form of the package field. */
internal fun wearDump(
    watchCaps: List<String> = listOf("+ capability_ecg"),
    hidden: Boolean = true,
    watchNodeId: String = "ddb4a2ee",
    watchInTable: Boolean = true,
    denylist: String = "{}",
    localCaps: List<String> = listOf("+ capability_bp", "+ capability_ecg"),
    watchIsLocal: Boolean = false,
    /** The nodes whose trusted-peers data is processed; null leaves the whole section out. */
    processed: List<String>? = listOf(watchNodeId),
): String {
    val field = if (hidden) "<hidden#${Integer.toHexString(PKG.hashCode())}>" else PKG
    val watchFlags = if (watchIsLocal) "local, isWatch: true" else "1 hops, isWatch: true"
    return buildString {
        appendLine("05-NodeService")
        appendLine("      Reachable Nodes:")
        appendLine("                                  name :         id : hops : isNearby :  isWatch")
        appendLine("                                 cloud :      cloud :    1 :    false :    false")
        if (watchInTable) appendLine("              Galaxy Watch5 Pro (8KTT) :   $watchNodeId :    1 :     true :     true")
        appendLine()
        if (processed != null) {
            appendLine("    Nodes with trusted peers data processed:")
            // Google Play services prints the ids with no separator, directly followed by the rule.
            appendLine((if (processed.isEmpty()) "    " else "      " + processed.joinToString("")) + "=================")
            appendLine("    Remote Peer Maps")
        }
        appendLine("97-CapabilityService")
        appendLine("    Capabilities:")
        appendLine("        App <<hidden#aaaaaaaa>, $GMS_SHA>:")
        appendLine("          Node 11111111 \"other\" (local, isWatch: false):")
        appendLine("            + other_cap")
        appendLine("        App <$field, 436de7a82237c5276ce85c270782a2b9b53d37ba>:")
        if (!watchIsLocal) {
            appendLine("          Node dddd68da \"phone\" (local, isWatch: false):")
            localCaps.forEach { appendLine("            $it") }
        }
        if (watchCaps.isNotEmpty() || watchIsLocal) {
            appendLine("          Node $watchNodeId \"Galaxy Watch5 Pro (8KTT)\" ($watchFlags):")
            watchCaps.forEach { appendLine("            $it") }
        }
        appendLine("          Node 5367a223 \"other phone\" (unreachable, isWatch: false):")
        appendLine("            + capability_ecg")
        appendLine("        App <com.android.vending, 38918a453d07199354f8b19af05ec6562ced5788>:")
        appendLine()
        appendLine("99-DataService")
        appendLine("    Denylist filter (archives still awaiting delivery)")
        appendLine("      $denylist")
    }
}

private fun gmsDenied(id: String = "ddb4a2ee") =
    "{$id=[AppKey[com.google.android.googlequicksearchbox,3891aaaa], AppKey[<hidden#4b8d7616>,9ca5bbbb], AppKey[com.google.android.gms,$GMS_SHA]]}"

class WearDataLayerDumpTest {
    @Test
    fun `the hidden hash is the hex of the package hash code`() {
        assertEquals("d5293c08", Integer.toHexString(PKG.hashCode()))
        assertTrue(matchesWearPackage("<hidden#d5293c08>", PKG))
        assertTrue(matchesWearPackage(PKG, PKG))
        assertFalse(matchesWearPackage("<hidden#4b8d7616>", PKG))
        assertFalse(matchesWearPackage("com.other", PKG))
    }

    @Test
    fun `parses reachable nodes, capability blocks and the denylist`() {
        val dump = parseWearDataLayerDump(wearDump(denylist = gmsDenied()))
        assertEquals(listOf("cloud", "ddb4a2ee"), dump.reachable.map { it.id })
        assertEquals(listOf(false, true), dump.reachable.map { it.isWatch })
        assertEquals("Galaxy Watch5 Pro (8KTT)", dump.reachable.last().name)
        assertEquals(3, dump.apps.size)
        val ours = dump.entriesOf(PKG)
        assertEquals(listOf("dddd68da", "ddb4a2ee", "5367a223"), ours.map { it.nodeId })
        assertTrue(ours[0].local)
        assertEquals(setOf("capability_bp", "capability_ecg"), ours[0].capabilities)
        assertTrue(ours[1].isWatch)
        assertTrue(ours[2].unreachable)
        assertEquals(setOf("com.google.android.googlequicksearchbox", "<hidden#4b8d7616>", "com.google.android.gms"), dump.denylist.getValue("ddb4a2ee").toSet())
    }

    @Test
    fun `an empty denylist and several nodes parse`() {
        assertTrue(parseWearDataLayerDump(wearDump()).denylist.isEmpty())
        val two = parseWearDataLayerDump(wearDump(denylist = "{aa11=[AppKey[a.b,01]], bb22=[AppKey[c.d,02], AppKey[com.google.android.gms,03]]}"))
        assertEquals(listOf("a.b"), two.denylist.getValue("aa11"))
        assertEquals(listOf("c.d", "com.google.android.gms"), two.denylist.getValue("bb22"))
    }

    @Test
    fun `lines starting with a minus are not capabilities`() {
        val dump = parseWearDataLayerDump(wearDump(watchCaps = listOf("- capability_ecg", "- capability_bp")))
        val watchEntry = dump.entriesOf(PKG).first { it.nodeId == "ddb4a2ee" }
        assertTrue(watchEntry.capabilities.isEmpty())
    }

    @Test
    fun `empty and garbled input give empty results and never throw`() {
        assertTrue(parseWearDataLayerDump("").isEmpty)
        assertTrue(parseWearDataLayerDump("Can't find service: wearable\n").isEmpty)
        assertTrue(parseWearDataLayerDump("\u0000�{{{=[[[\n  App <\n  Node \"\n+ x\n    Denylist filter\n{a=[AppKey[").let { it.apps.isEmpty() && it.reachable.isEmpty() })
        assertTrue(parseWearDataLayerDump("Reachable Nodes:\n name : id\n   x : y : z\n").reachable.isEmpty())
    }

    // trusted-peers data

    @Test
    fun `the processed nodes are read from the dump, broken, healthy, concatenated or absent`() {
        val broken = "    Nodes with trusted peers data processed:\n    =================\n    Remote Peer Maps\n"
        assertEquals("", parseWearDataLayerDump(broken).processedNodes)
        val healthy = "    Nodes with trusted peers data processed:\n      ddb4a2ee=================\n    Remote Peer Maps\n" +
            "      Remote Peer Map for node: ddb4a2ee; Size: 8\n"
        assertEquals("ddb4a2ee", parseWearDataLayerDump(healthy).processedNodes)
        assertEquals("ddb4a2ee5367a223", parseWearDataLayerDump(wearDump(processed = listOf("ddb4a2ee", "5367a223"))).processedNodes)
        assertNull(parseWearDataLayerDump(wearDump(processed = null)).processedNodes)
        // The section does not swallow what follows it.
        assertEquals(3, parseWearDataLayerDump(wearDump(processed = emptyList())).apps.size)
        assertEquals(listOf("cloud", "ddb4a2ee"), parseWearDataLayerDump(wearDump()).reachable.map { it.id })
    }

    private fun trust(phone: String?, watch: String? = null) =
        classifyWearTrust(
            phone?.let(::parseWearDataLayerDump),
            watch?.let { dump -> runBlocking { readWatchNodeIds { if (it == WEAR_DUMP_COMMAND) dump else null } } },
        )

    @Test
    fun `every trust verdict`() {
        assertEquals(WearTrustState.PhoneUnavailable, trust(null))
        assertEquals(WearTrustState.NoWearService, trust("No services match: x\n"))
        assertEquals(WearTrustState.WatchNotSeen, trust(wearDump(watchInTable = false, watchCaps = emptyList())))
        assertEquals(WearTrustState.Unknown, trust(wearDump(processed = null)))
        assertEquals(WearTrustState.Processed, trust(wearDump()))
        assertEquals(WearTrustState.Missing, trust(wearDump(processed = emptyList())))
        assertEquals(WearTrustState.Processed, trust(wearDump(processed = listOf("5367a223", "ddb4a2ee"))))
    }

    @Test
    fun `only the watch over ADB is checked when it names its node`() {
        // Two watches: the other one is processed, the one over ADB is not (and the reverse).
        fun phone(processed: List<String>) = wearDump(processed = processed).replace(
            "                                 cloud :      cloud :    1 :    false :    false",
            "                                 cloud :      cloud :    1 :    false :    false\n" +
                "                      Other Watch :   77aa77aa :    1 :     true :     true",
        )
        val overAdb = wearDump(watchIsLocal = true)
        assertEquals(WearTrustState.Missing, trust(phone(listOf("77aa77aa")), overAdb))
        assertEquals(WearTrustState.Processed, trust(phone(listOf("ddb4a2ee")), overAdb))
        // The phone does not see the watch over ADB: the others say nothing about it.
        assertEquals(WearTrustState.WatchNotSeen, trust(phone(listOf("ddb4a2ee", "77aa77aa")), wearDump(watchNodeId = "99999999", watchIsLocal = true)))
        // Neither does the phone's list when the watch does not say which node it is.
        assertEquals(WearTrustState.WatchUnidentified, trust(phone(listOf("ddb4a2ee", "77aa77aa")), "No services match\n"))
        // Without a watch over ADB, every watch must be processed.
        assertEquals(WearTrustState.Missing, trust(phone(listOf("ddb4a2ee"))))
        assertEquals(WearTrustState.Processed, trust(phone(listOf("ddb4a2ee", "77aa77aa"))))
    }

    @Test
    fun `the watch's own id comes from Wear OS China when Google Play services does not have it`() {
        fun ids(vararg outputs: Pair<String, String?>) = runBlocking { readWatchNodeIds { outputs.toMap()[it] } }
        val own = wearDump(watchIsLocal = true)
        assertEquals(setOf("ddb4a2ee"), ids(WEAR_DUMP_COMMAND to own))
        assertEquals(setOf("ddb4a2ee"), ids(WEAR_DUMP_COMMAND to "No services match\n", WEAR_DUMP_COMMAND_CN to own))
        assertEquals(emptySet<String>(), ids())
        // The phone in its own dump is no watch.
        assertEquals(emptySet<String>(), ids(WEAR_DUMP_COMMAND to wearDump()))
    }

    // classification

    private fun verdict(phone: String?, watch: String? = null) =
        classifyWearDataLayer(PKG, phone?.let(::parseWearDataLayerDump), watch?.let(::parseWearDataLayerDump))

    @Test
    fun `no phone dump is unavailable, and a dump without the service is told apart`() {
        assertEquals(WearDataLayerVerdict.PhoneUnavailable, verdict(null))
    }

    @Test
    fun `a stopped pairing attempt is off only when a setting says so`() {
        val on = io.openshm.patcher.device.DebugSetupState(developerOptions = true, adbWifi = true)
        assertEquals(PhoneAdbMiss.WirelessDebuggingOff, pairingMiss(io.openshm.patcher.device.DebugSetupState(adbWifi = false), trusted = true))
        assertEquals(PhoneAdbMiss.WirelessDebuggingOff, pairingMiss(io.openshm.patcher.device.DebugSetupState(developerOptions = false, adbWifi = true), trusted = false))
        assertEquals(PhoneAdbMiss.NotPaired, pairingMiss(on, trusted = false))
        assertEquals(PhoneAdbMiss.NotPaired, pairingMiss(io.openshm.patcher.device.DebugSetupState(), trusted = false))
        assertEquals(PhoneAdbMiss.Other, pairingMiss(io.openshm.patcher.device.DebugSetupState(debuggingBlocked = true, adbWifi = false), trusted = false))
    }

    @Test
    fun `a trusted phone that did not reconnect is not reported as unpaired`() {
        val on = io.openshm.patcher.device.DebugSetupState(developerOptions = true, adbWifi = true)
        assertEquals(PhoneAdbMiss.Other, pairingMiss(on, trusted = true))
        assertEquals(PhoneAdbMiss.Other, pairingMiss(io.openshm.patcher.device.DebugSetupState(), trusted = true))
        assertEquals(WearDataLayerVerdict.NoWearService, verdict("Can't find service\n"))
        assertEquals(WearDataLayerVerdict.NoWearService, verdict("No services match: $WEAR_DUMP_COMMAND_SPEC\n"))
        assertEquals(WearDataLayerVerdict.NoWearService, verdict(""))
    }

    private val WEAR_DUMP_COMMAND_SPEC = "com.google.android.gms/.wearable.service.WearableService"

    private fun fallback(vararg outputs: Pair<String, String?>): Pair<String?, List<String>> {
        val ran = ArrayList<String>()
        val map = outputs.toMap()
        val result = runBlocking { readWearDumpWithFallback { cmd -> ran += cmd; map[cmd] } }
        return result?.text to ran
    }

    private fun fromChina(vararg outputs: Pair<String, String?>): Boolean? {
        val map = outputs.toMap()
        return runBlocking { readWearDumpWithFallback { cmd -> map[cmd] } }?.fromWearOsChina
    }

    @Test
    fun `the source flag follows the dump that was picked`() {
        val idle = wearDump(watchInTable = false, watchCaps = emptyList())
        val full = wearDump()
        assertEquals(true, fromChina(WEAR_DUMP_COMMAND to "No services match\n", WEAR_DUMP_COMMAND_CN to full))
        assertEquals(true, fromChina(WEAR_DUMP_COMMAND to idle, WEAR_DUMP_COMMAND_CN to full))
        assertEquals(false, fromChina(WEAR_DUMP_COMMAND to full))
        assertEquals(false, fromChina(WEAR_DUMP_COMMAND to idle, WEAR_DUMP_COMMAND_CN to "No services match\n"))
        assertEquals(false, fromChina(WEAR_DUMP_COMMAND to "", WEAR_DUMP_COMMAND_CN to ""))
        assertNull(fromChina())
    }

    @Test
    fun `an I-O error on the China query keeps the Google Play services dump`() {
        val idle = wearDump(watchInTable = false, watchCaps = emptyList())
        val logged = ArrayList<String>()
        val result = runBlocking {
            readWearDumpWithFallback { cmd ->
                safeWearShell(cmd, { logged += it.javaClass.simpleName }) {
                    if (it == WEAR_DUMP_COMMAND_CN) throw java.io.IOException("secret output") else idle
                }
            }
        }
        assertEquals(idle, result?.text)
        assertEquals(false, result?.fromWearOsChina)
        assertEquals(listOf("IOException"), logged)
        // A failure of the first command is still "no shell".
        assertNull(runBlocking { readWearDumpWithFallback { cmd -> safeWearShell(cmd, {}) { throw java.io.IOException() } } })
    }

    @Test
    fun `the China host is tried when Google Play services has no dump`() {
        val full = wearDump()
        val (out, ran) = fallback(WEAR_DUMP_COMMAND to "No services match\n", WEAR_DUMP_COMMAND_CN to full)
        assertEquals(full, out)
        assertEquals(listOf(WEAR_DUMP_COMMAND, WEAR_DUMP_COMMAND_CN), ran)
    }

    @Test
    fun `the China host is not asked when Google Play services answers`() {
        val full = wearDump()
        val (out, ran) = fallback(WEAR_DUMP_COMMAND to full)
        assertEquals(full, out)
        assertEquals(listOf(WEAR_DUMP_COMMAND), ran)
    }

    @Test
    fun `an idle Google Play services without the watch loses to the China host that has it`() {
        val idle = wearDump(watchInTable = false, watchCaps = emptyList())
        val china = wearDump()
        assertEquals(china, fallback(WEAR_DUMP_COMMAND to idle, WEAR_DUMP_COMMAND_CN to china).first)
        // Neither shows the watch: the Google Play services dump is kept, so the row says the watch is not seen.
        assertEquals(idle, fallback(WEAR_DUMP_COMMAND to idle, WEAR_DUMP_COMMAND_CN to "No services match\n").first)
    }

    @Test
    fun `a stale unreachable watch in Google Play services does not stop the China host`() {
        val stale = wearDump(watchInTable = false).replace("(1 hops, isWatch: true)", "(unreachable, isWatch: true)")
        assertTrue(stale.contains("(unreachable, isWatch: true)"))
        val china = wearDump()
        assertEquals(china, fallback(WEAR_DUMP_COMMAND to stale, WEAR_DUMP_COMMAND_CN to china).first)
    }

    @Test
    fun `two empty answers keep the raw output, and no shell gives null`() {
        assertEquals("Can't find service\n", fallback(WEAR_DUMP_COMMAND to "Can't find service\n", WEAR_DUMP_COMMAND_CN to "nothing").first)
        assertEquals("", fallback(WEAR_DUMP_COMMAND to "", WEAR_DUMP_COMMAND_CN to null).first)
        assertNull(fallback().first)
    }

    @Test
    fun `no reachable watch node means the phone does not see the watch`() {
        assertEquals(WearDataLayerVerdict.WatchNotSeen, verdict(wearDump(watchInTable = false, watchCaps = emptyList())))
    }

    @Test
    fun `a watch node with capabilities passes, with the hidden hash or the plain name`() {
        assertEquals(WearDataLayerVerdict.Seen, verdict(wearDump(hidden = true)))
        assertEquals(WearDataLayerVerdict.Seen, verdict(wearDump(hidden = false)))
    }

    @Test
    fun `capabilities of another package do not count`() {
        val other = wearDump().replace("<hidden#d5293c08>", "<hidden#12345678>")
        assertEquals(WearDataLayerVerdict.NotReceived, verdict(other))
    }

    @Test
    fun `the gms denylist entry for the watch is the unfinished transfer`() {
        val phone = wearDump(watchCaps = emptyList(), denylist = gmsDenied())
        assertEquals(WearDataLayerVerdict.TransferPending, verdict(phone))
        // still the transfer when the watch is silent too: the phone side is what to fix first
        assertEquals(WearDataLayerVerdict.TransferPending, verdict(phone, wearDump(localCaps = emptyList(), watchCaps = emptyList(), watchIsLocal = true)))
    }

    @Test
    fun `a denylist entry of another node is not the transfer`() {
        assertEquals(WearDataLayerVerdict.NotReceived, verdict(wearDump(watchCaps = emptyList(), denylist = gmsDenied("99999999"))))
    }

    @Test
    fun `a silent watch is told apart from a phone that does not receive`() {
        val phone = wearDump(watchCaps = emptyList())
        val silentWatch = wearDump(watchCaps = emptyList(), watchIsLocal = true)
        val publishingWatch = wearDump(watchCaps = listOf("+ capability_ecg"), watchIsLocal = true)
        assertEquals(WearDataLayerVerdict.WatchNotPublishing, verdict(phone, silentWatch))
        assertEquals(WearDataLayerVerdict.NotReceived, verdict(phone, publishingWatch))
        assertEquals(WearDataLayerVerdict.NotReceived, verdict(phone, null))
        assertEquals(WearDataLayerVerdict.NotReceived, verdict(phone, "garbled"))
    }

    @Test
    fun `the empty dump is empty`() {
        assertTrue(WearDataLayerDump.EMPTY.isEmpty)
    }
}
