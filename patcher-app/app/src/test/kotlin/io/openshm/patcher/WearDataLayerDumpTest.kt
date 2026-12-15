package io.openshm.patcher

import io.openshm.patcher.ui.screens.selftest.WearDataLayerDump
import io.openshm.patcher.ui.screens.selftest.WearDataLayerVerdict
import io.openshm.patcher.ui.screens.selftest.classifyWearDataLayer
import io.openshm.patcher.ui.screens.selftest.matchesWearPackage
import io.openshm.patcher.ui.screens.selftest.parseWearDataLayerDump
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

    // classification

    private fun verdict(phone: String?, watch: String? = null) =
        classifyWearDataLayer(PKG, phone?.let(::parseWearDataLayerDump), watch?.let(::parseWearDataLayerDump))

    @Test
    fun `no phone dump is unavailable and an unreadable one too`() {
        assertEquals(WearDataLayerVerdict.PhoneUnavailable, verdict(null))
        assertEquals(WearDataLayerVerdict.PhoneUnavailable, verdict("Can't find service\n"))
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
