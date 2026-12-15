package io.openshm.patcher

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.LEGACY_KNOWN_APPS
import io.openshm.patcher.data.LoadedCatalogue
import io.openshm.patcher.data.SetupSession
import io.openshm.patcher.data.seedNewApps
import io.openshm.patcher.ui.screens.acquire.optionalToggles
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Seeding of the stored setup when a catalogue is loaded at start or adopted while the process runs: new
 * `offByDefault` patterns and new optional apps are added once, explicit choices survive.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SetupSeedingTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val real = TestCatalogue.load()
    private val allApps = real.apps.map { it.id }.toSet()
    private val offByDefault = real.engine.patterns.values.filter { it.offByDefault }.map { it.id }.toSet()

    private val renamed = offByDefault.first()

    /** The repository catalogue in which one `offByDefault` pattern got a new id: a catalogue update adding it. */
    private val withNewPattern: LoadedCatalogue by lazy {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pem = "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pair.public.encoded) + "\n-----END PUBLIC KEY-----\n"
        val text = String(TestCatalogue.bytes, Charsets.UTF_8)
        val edited = text.replace("\"$renamed\"", "\"$renamed-new\"")
        assertTrue(edited != text)
        val bytes = edited.toByteArray(Charsets.UTF_8)
        val sig = Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(bytes); sign() }
        AppCatalogue.fromBytes(bytes, sig, pem, BuildConfig.VERSION_CODE, TestCatalogue.locales)
    }

    private val prefs: SharedPreferences get() = context.getSharedPreferences("setup", Context.MODE_PRIVATE)

    private fun storeSetup(edit: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().clear().apply { edit() }.commit()
    }

    @Before fun setUp() {
        assertTrue("the test needs an offByDefault pattern in the catalogue", offByDefault.isNotEmpty())
        AppCatalogue.install(real)
    }

    @After fun tearDown() {
        prefs.edit().clear().commit()
        SetupSession.resetForTests()
        AppCatalogue.install(real)
    }

    @Test fun anAdoptedCatalogueSeedsItsNewOffByDefaultPatternAtOnceAndAnExplicitOnSurvives() {
        // an existing setup that has seen every optional pattern and switched none off
        storeSetup {
            putString("watchProfile", "WearOs5")
            putStringSet("knownOptionalPatches", real.engine.patterns.values.filter { it.optional }.map { it.id }.toSet())
            putStringSet("disabledPatches", emptySet())
        }
        SetupSession.init(context)
        assertTrue(SetupSession.state.value.disabledPatches.isEmpty())

        // the update brings a new offByDefault pattern: off now, not only after the next start
        val added = "$renamed-new"
        AppCatalogue.install(withNewPattern)
        SetupSession.onCatalogueChanged(withNewPattern.engine)
        assertEquals(setOf(added), SetupSession.state.value.disabledPatches)
        assertEquals(setOf(added), prefs.getStringSet("disabledPatches", null))

        // the user turns it on; a second adoption and a restart keep it on
        SetupSession.update { it.copy(disabledPatches = it.disabledPatches - added) }
        SetupSession.onCatalogueChanged(withNewPattern.engine)
        assertFalse(added in SetupSession.state.value.disabledPatches)
        SetupSession.init(context)
        assertFalse(added in SetupSession.state.value.disabledPatches)
    }

    @Test fun onCatalogueChangedBeforeInitChangesNothing() {
        SetupSession.resetForTests()
        SetupSession.onCatalogueChanged(real.engine)
        assertTrue(SetupSession.state.value.disabledPatches.isEmpty())
        assertTrue(SetupSession.state.value.skippedApps.isEmpty())
    }

    @Test fun aFirstRunKeepsEveryAppOn() {
        storeSetup { }
        SetupSession.init(context)
        assertTrue(SetupSession.state.value.skippedApps.isEmpty())
        assertTrue(SetupSession.newApps.value.isEmpty())
        assertEquals(allApps, prefs.getStringSet("knownApps", null))
    }

    @Test fun anUpgradedSetupKeepsItsAppsThroughTheLegacyBaseline() {
        storeSetup {
            putString("watchProfile", "WearOs5")
            putStringSet("skippedApps", setOf("samsung-health"))
        }
        SetupSession.init(context)
        assertEquals(setOf("samsung-health"), SetupSession.state.value.skippedApps)
        assertTrue(SetupSession.newApps.value.isEmpty())
        assertEquals(allApps, prefs.getStringSet("knownApps", null))
    }

    @Test fun aNewOptionalAppIsOffForAnExistingSetupUntilTheUserTurnsItOn() {
        // this setup has seen every app but alarm: to it, alarm is new
        storeSetup {
            putString("watchProfile", "WearOs5")
            putStringSet("knownApps", allApps - "alarm")
        }
        SetupSession.init(context)
        assertEquals(setOf("alarm"), SetupSession.state.value.skippedApps)
        assertEquals(setOf("alarm"), SetupSession.newApps.value)
        val toggles = optionalToggles(real, 34, SetupSession.state.value.skippedApps, SetupSession.newApps.value)
        assertEquals(listOf("alarm"), toggles.filter { it.isNew }.map { it.app.id })
        assertFalse(toggles.single { it.app.id == "alarm" }.enabled)

        SetupSession.update { it.copy(skippedApps = it.skippedApps - "alarm") }
        SetupSession.onCatalogueChanged(real.engine)
        assertTrue(SetupSession.state.value.skippedApps.isEmpty())
        SetupSession.init(context)
        assertTrue(SetupSession.state.value.skippedApps.isEmpty())
        assertTrue(SetupSession.newApps.value.isEmpty())
    }

    @Test fun seedNewAppsCases() {
        val engine = real.engine
        val first = seedNewApps(null, null, existingUser = false, catalogue = engine)
        assertEquals(emptySet<String>(), first.skipped)
        assertEquals(allApps, first.known)
        val legacy = seedNewApps(setOf("bridge"), null, existingUser = true, catalogue = engine)
        assertEquals(setOf("bridge"), legacy.skipped)
        assertTrue(legacy.fresh.isEmpty())
        assertTrue(allApps.containsAll(LEGACY_KNOWN_APPS))
        val fresh = seedNewApps(emptySet(), setOf("health-monitor"), existingUser = true, catalogue = engine)
        assertEquals(allApps - "health-monitor", fresh.skipped)
        assertEquals(allApps - "health-monitor", fresh.fresh)
        assertEquals(allApps, fresh.known)
        // alarm requires bridge: a setup that already has alarm keeps it, so a "new" bridge is not switched off
        // (it would silently drop alarm); a setup that skipped alarm gets bridge off as usual.
        val kept = seedNewApps(emptySet(), setOf("health-monitor", "alarm"), existingUser = true, catalogue = engine)
        assertFalse("bridge" in kept.skipped)
        assertFalse("alarm" in real.effectiveSkipped(kept.skipped))
        val dropped = seedNewApps(setOf("alarm"), setOf("health-monitor", "alarm"), existingUser = true, catalogue = engine)
        assertTrue("bridge" in dropped.skipped)
    }
}
