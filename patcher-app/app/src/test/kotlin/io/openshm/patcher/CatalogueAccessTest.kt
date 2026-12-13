package io.openshm.patcher

import io.openshm.patcher.build.BuiltBuild
import io.openshm.patcher.build.BuiltRecord
import io.openshm.patcher.build.buildFacts
import io.openshm.patcher.build.factGrants
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.LoadedCatalogue
import io.openshm.patcher.ui.screens.home.updateOfferFor
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The grants and apps recorded with a build, and the Home update offer listing what an update adds. */
class CatalogueAccessTest {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val pem = "-----BEGIN PUBLIC KEY-----\n" +
        Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pair.public.encoded) + "\n-----END PUBLIC KEY-----\n"

    private fun load(serial: Long, edit: (String) -> String = { it }): LoadedCatalogue {
        val base = String(TestCatalogue.bytes, Charsets.UTF_8).replace(Regex("\"serial\": \\d+,"), "\"serial\": $serial,")
        val bytes = edit(base).toByteArray(Charsets.UTF_8)
        val sig = Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(bytes); sign() }
        return AppCatalogue.fromBytes(bytes, sig, pem, BuildConfig.VERSION_CODE, TestCatalogue.locales)
    }

    private val ids = listOf("shm-phone", "shm-watch", "bridge-watch", "alarm-fork", "bridge-phone")
    private val noAlarm = listOf("shm-phone", "shm-watch", "bridge-watch", "bridge-phone")
    private val usageStats = "appop:mode=allow,op=GET_USAGE_STATS"
    private val alarmListener = "notificationListener:component=.SamsungAlarmListener"
    private val watchSha = "e3858b5e7b1d37f6b602521f676fcf57ebf137323ce6ae3f113aedccede64bcd"
    private val bridgeAnchor = "\"why\": \"grant.why.battery_bridge\"\n      }"
    private val cameraForBridge: (String) -> String = {
        assertTrue(bridgeAnchor in it)
        it.replace(bridgeAnchor, "$bridgeAnchor,\n      {\"kind\": \"permission\", \"name\": \"android.permission.CAMERA\", \"why\": \"grant.why.calls\"}")
    }

    private fun built(catalogue: LoadedCatalogue, facts: Map<String, String>) =
        BuiltBuild("k", "p", catalogue.serial, 0, listOf(BuiltRecord("shm-phone", "x", 1, "ff")), facts)

    @Test fun factsRecordTheGrantsOfEachOutputAndTheSelectedApps() {
        val c = load(5)
        val facts = buildFacts(c, ids)
        val bridge = facts.getValue("grants.bridge-watch").split(";")
        assertTrue(usageStats in bridge && alarmListener in bridge)
        assertEquals(bridge.sorted(), bridge)
        assertEquals("alarm;bridge;health-monitor", facts["apps"])
        // ids of the outputs only: no grants of an output outside the build
        assertFalse("grants.shealth-phone" in facts)
    }

    @Test fun alarmOnlyGrantsAreLeftOutWhileTheAlarmAppIsSkipped() {
        val c = load(5)
        val facts = buildFacts(c, noAlarm, skippedApps = setOf("alarm"))
        val bridge = facts.getValue("grants.bridge-watch").split(";")
        assertFalse(usageStats in bridge || alarmListener in bridge)
        assertTrue("permission:name=android.permission.BLUETOOTH_CONNECT" in bridge)
        assertEquals("bridge;health-monitor", facts["apps"])
        // skipping what alarm requires skips alarm too
        assertTrue(factGrants(c, "bridge-watch", setOf("bridge")).none { it.forApp != null })
        assertEquals(2, factGrants(c, "bridge-watch", emptySet()).count { it.forApp == "alarm" })
    }

    @Test fun aNewGrantAloneOffersAnAccessUpdateWithItsReason() {
        val old = load(5)
        val new = load(6, cameraForBridge)
        val offer = updateOfferFor(new, built(old, buildFacts(old, ids)), ids)!!
        assertTrue(offer.accessOnly)
        assertEquals(emptyList<String>(), offer.newApps)
        val grant = offer.newGrants.single()
        assertEquals(new.output("bridge-watch").label, grant.outputLabel)
        assertEquals("CAMERA", grant.grant.name)
        assertEquals(new.text.get("grant.why.calls"), grant.grant.why)
    }

    @Test fun newGrantsAreListedWithAnInputUpdate() {
        val old = load(5)
        val new = load(6) { cameraForBridge(it).replace(watchSha, "b".repeat(64)) }
        val offer = updateOfferFor(new, built(old, buildFacts(old, ids)), ids)!!
        assertFalse(offer.accessOnly || offer.patchesOnly)
        assertEquals(listOf("CAMERA"), offer.newGrants.map { it.grant.name })
    }

    @Test fun anAppTheUserAddedIsListedWithItsGrants() {
        val old = load(5)
        val new = load(6)
        val record = built(old, buildFacts(old, noAlarm, skippedApps = setOf("alarm")))
        val offer = updateOfferFor(new, record, ids)!!
        assertTrue(offer.accessOnly)
        assertEquals(listOf(new.apps.single { it.id == "alarm" }.title), offer.newApps)
        val bridge = offer.newGrants.filter { it.outputLabel == new.output("bridge-watch").label }.map { it.grant.name }
        assertEquals(listOf("GET_USAGE_STATS", ".SamsungAlarmListener"), bridge)
        assertTrue(offer.newGrants.any { it.outputLabel == new.output("alarm-fork").label })
    }

    @Test fun noAccessOfferWithoutChangesOrForOldRecords() {
        val old = load(5)
        // same grants and apps, newer serial: nothing to offer
        assertNull(updateOfferFor(load(6), built(old, buildFacts(old, ids)), ids))
        // a record from before grants and apps were recorded: no access diff, no access-only offer
        val legacy = buildFacts(old, ids).filterKeys { it.startsWith("input.") || it.startsWith("patches.") }
        assertNull(updateOfferFor(load(6, cameraForBridge), built(old, legacy), ids))
        val withInput = updateOfferFor(load(6) { cameraForBridge(it).replace(watchSha, "b".repeat(64)) }, built(old, legacy), ids)!!
        assertEquals(emptyList<Any>(), withInput.newGrants)
        // the same catalogue serial is not an update, whatever the selection
        assertNull(updateOfferFor(old, built(old, buildFacts(old, noAlarm, skippedApps = setOf("alarm"))), ids))
    }
}
