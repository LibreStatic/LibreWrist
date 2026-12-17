package io.openshm.patcher

import io.openshm.patcher.data.Device
import io.openshm.patcher.data.GrantKind
import io.openshm.patcher.data.VariantChip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The verified catalogue, mapped into the app model, must show what the screens always showed. */
class AppCatalogueTest {
    private val c = TestCatalogue.load()

    @Test
    fun serialAndInputs() {
        assertEquals(72L, c.serial)
        assertEquals("grants[].forApp needs CI run 73", 73L, c.engine.minAppVersion)
        assertEquals(
            listOf(
                listOf("shm-phone", "Samsung Health Monitor (phone)", "1.5.3.011", "Phone",
                    "77bcaad49db107f3fbb5526d1181229e44ccfa73d4053603400a5014913ee834", "com.samsung.android.shealthmonitor",
                    "samsung-electronics-co-ltd/samsung-health-monitor-2", "[ApkNotBundle, NoDpi, MinAndroid11]"),
                listOf("shm-watch", "Samsung Health Monitor (Wear OS)", "1.5.2.009", "Watch",
                    "e3858b5e7b1d37f6b602521f676fcf57ebf137323ce6ae3f113aedccede64bcd", "com.samsung.android.shealthmonitor",
                    "samsung-electronics-co-ltd/samsung-health-monitor-wear-os", "[ApkNotBundle, NoDpi]"),
                listOf("alarm-watch", "Alarm (Wear OS)", "1.3.05.5", "Watch",
                    "fdbb5942a3b2a6c5b9c7c1c333a0e5e669732b1dc5a27f8b63e3b9c62c621151", "com.samsung.android.watch.alarm",
                    "samsung-electronics-co-ltd/alarm-wear-os", "[ApkNotBundle, NoDpi, MinAndroid14]"),
                listOf("shealth-phone", "Samsung Health", "7.2.0.045", "Phone",
                    "1a55613d62b1f4020bef327a7b40ba2306a2ef85a43ad26b4a2b8b6ea54cf4be", "com.sec.android.app.shealth",
                    "samsung-electronics-co-ltd/s-health", "[ApkNotBundle, NoDpi]"),
                // the China build: only on YingYongBao, so no APKMirror slug
                listOf("shealth-phone-cn", "Samsung Health (China)", "7.1.4.004", "Phone",
                    "81158c222d4ca76e31204a361d1cbe455092082c8a3910b23921d0226b4d1a58", "com.sec.android.app.shealth",
                    "", "[ApkNotBundle, NoDpi]"),
            ),
            c.inputs.map {
                listOf(it.id, it.label, it.versionName, it.device.name, it.sha256, it.packageName, it.apkMirrorSlug,
                    it.variantChips.toString())
            },
        )
        assertEquals(
            "https://www.apkmirror.com/apk/samsung-electronics-co-ltd/alarm-wear-os/",
            c.input("alarm-watch").mirrorUrl,
        )
        assertEquals(
            listOf(
                "https://www.apkmirror.com/apk/samsung-electronics-co-ltd/samsung-health-monitor-2/samsung-health-monitor-1-5-3-011-release/",
                "https://www.apkmirror.com/apk/samsung-electronics-co-ltd/samsung-health-monitor-wear-os/samsung-health-monitor-wear-os-1-5-2-009-release/",
                "https://www.apkmirror.com/apk/samsung-electronics-co-ltd/alarm-wear-os/alarm-wear-os-1-3-05-5-release/",
                "https://www.apkmirror.com/apk/samsung-electronics-co-ltd/s-health/samsung-health-7-2-0-045-release/",
            ),
            c.inputs.filter { it.onApkMirror }.map { io.openshm.patcher.data.ApkMirrorGuide.startUrl(it) },
        )
        assertEquals(listOf(true, true, true, true, false), c.inputs.map { it.onApkMirror })
        assertEquals(listOf(false, false, false, false, true), c.inputs.map { it.onYyb })
        assertEquals(listOf("arm64-v8a", "armeabi-v7a"), c.input("shm-phone").abis)
    }

    @Test
    fun outputsInInstallOrder() {
        assertEquals(
            listOf(
                listOf("shm-phone", "Samsung Health Monitor (patched)", "Phone", "com.samsung.android.shealthmonitors", "shm-phone"),
                listOf("shm-watch", "Samsung Health Monitor for Wear OS (patched)", "Watch", "com.samsung.android.shealthmonitors", "shm-watch"),
                listOf("bridge-watch", "Bridge for the watch", "Watch", "\${PKG_PREFIX}.shmbridge.watch", "null"),
                listOf("alarm-fork", "Phone alarms on the watch", "Watch", "\${PKG_PREFIX}.shmbridge.alarm", "alarm-watch"),
                listOf("bridge-phone", "Bridge for the phone", "Phone", "\${PKG_PREFIX}.shmbridge.phone", "null"),
                listOf("shealth-phone", "Samsung Health+ (patched)", "Phone", "\${PKG_PREFIX}.shealth", "shealth-phone"),
            ),
            c.outputs.map { listOf(it.id, it.label, it.device.name, it.packageTemplate, it.inputId.toString()) },
        )
    }

    @Test
    fun patchesKeepOrderTitlesAndInjections() {
        assertEquals(
            listOf("generic-manufacturer-check", "generic-vendor-check", "shm-min-age-22-to-16", "shm-supported-type-ordinals",
                "shm-region-supportedtype", "shm-region-countrylist", "shm-root-packagevalidator", "shm-force-update-response",
                "shm-force-update-pref", "shm-main-gates", "shm-setup-network-gate", "shm-sleep-apnea-support", "shm-sleep-countries", "shm-home-tabs-fallback", "shm-ihrn-countries", "shm-bp-worldwide", "shm-provider-callers", "shm-samsung-health-link-off", "phone-rebrand-gms", "shm-wear-trusted-peers",
                "shm-launcher-badge"),
            c.patches("shm-phone").map { it.id },
        )
        val watch = c.patches("shm-watch")
        assertEquals(22, watch.size)
        assertEquals("watch-mod", watch.last().id)
        assertEquals("Health Tracking module", watch.last().title)
        assertTrue(watch.last().injection)
        assertEquals("Adds the module that talks to the Health Tracking service.", watch.last().description)
        assertEquals("Manufacturer check", watch.first().title)
        assertFalse(watch.first().injection)
        val alarm = c.patches("alarm-watch")
        assertEquals(18, alarm.size)
        assertEquals("alarm-fork", alarm.last().id)
        assertEquals("Alarm link module", alarm.last().title)
        val shealth = c.patches("shealth-phone")
        assertEquals(17, shealth.size)
        assertEquals("shealth-link", shealth.last().id)
        assertEquals("Watch data link module", shealth.last().title)
        assertTrue(shealth.last().injection)
        assertEquals("Adds the module that writes watch steps, heart rate and sleep into Samsung Health+ without the Samsung cloud.", shealth.last().description)
        assertEquals(20 + 22 + 17, c.patternCount(listOf("shm-phone", "shm-watch", "alarm-watch")))
        assertTrue(c.patchSets.flatMap { it.patches }.all { it.description.isNotBlank() })
    }

    @Test
    fun grantsKeepKindsAndShortNames() {
        fun names(id: String) = c.grants.getValue(id).map { "${it.kind}:${it.name}:${it.optional}" }
        assertEquals(listOf("Permission:BLUETOOTH_CONNECT:false", "Permission:BLUETOOTH_SCAN:false"), names("shm-phone"))
        assertEquals(
            listOf("Permission:BODY_SENSORS:false", "Permission:BODY_SENSORS_BACKGROUND:false", "Permission:READ_HEART_RATE:false",
                "Permission:READ_OXYGEN_SATURATION:false", "Permission:ACTIVITY_RECOGNITION:false", "Permission:BLUETOOTH_CONNECT:false",
                "Permission:POST_NOTIFICATIONS:false", "Permission:READ_ADDITIONAL_HEALTH_DATA:true",
                "AppOp:SCHEDULE_EXACT_ALARM:false",
                "GlobalSetting:hidden_api_blacklist_exemptions:false", "BatteryExemption:deviceIdleWhitelist:false",
                "AppOp:SYSTEM_ALERT_WINDOW:false"),
            names("shm-watch"),
        )
        assertEquals(
            listOf("Permission:POST_NOTIFICATIONS:false", "Permission:BLUETOOTH_CONNECT:false", "Permission:ACTIVITY_RECOGNITION:false",
                "Permission:READ_HEART_RATE:true", "Permission:READ_HEALTH_DATA_IN_BACKGROUND:true", "Permission:BODY_SENSORS:true",
                "Permission:BODY_SENSORS_BACKGROUND:true", "Permission:READ_PHONE_STATE:false",
                "Permission:ANSWER_PHONE_CALLS:false", "AppOp:SCHEDULE_EXACT_ALARM:false", "AppOp:USE_FULL_SCREEN_INTENT:false",
                "AppOp:SYSTEM_ALERT_WINDOW:false", "AppOp:GET_USAGE_STATS:false", "AppOp:MANAGE_ONGOING_CALLS:false",
                "NotificationListener:.SamsungAlarmListener:false", "BatteryExemption:deviceIdleWhitelist:false"),
            names("bridge-watch"),
        )
        assertEquals(
            listOf("Permission:POST_NOTIFICATIONS:false", "AppOp:USE_FULL_SCREEN_INTENT:false", "BatteryExemption:deviceIdleWhitelist:false"),
            names("alarm-fork"),
        )
        assertEquals(8, c.grants.getValue("bridge-phone").size)
        assertEquals("BatteryExemption:deviceIdleWhitelist:false", names("bridge-phone").last())
        assertEquals("permission", c.grants.getValue("bridge-watch").first().engine?.kind)
    }

    @Test
    fun stockApps() {
        val stock = c.stockAppsToDisable.single()
        assertEquals(Device.Watch, stock.device)
        assertEquals("com.samsung.android.shealthmonitor", stock.packageName)
        assertEquals("Samsung Health Monitor (stock)", stock.label)
        assertTrue(stock.optional)
        assertEquals("The stock watch app keeps showing its regional error and is no longer needed. The patched copy replaces it.", stock.reason)
    }

    @Test
    fun minimumAndroidChipThresholds() {
        fun chips(minSdk: Long) = io.openshm.patcher.data.LoadedCatalogue.chipsOf(mapOf("minSdk" to minSdk))
        assertEquals(emptyList<VariantChip>(), chips(30))
        assertEquals(listOf(VariantChip.MinAndroid11), chips(31))
        assertEquals(listOf(VariantChip.MinAndroid11), chips(33))
        assertEquals(listOf(VariantChip.MinAndroid14), chips(34))
        assertEquals(listOf(VariantChip.MinAndroid14), chips(36))
    }

    @Test
    fun grantKindsAreAllMapped() {
        assertEquals(
            setOf(GrantKind.Permission, GrantKind.AppOp, GrantKind.GlobalSetting, GrantKind.NotificationListener, GrantKind.BatteryExemption),
            c.grants.values.flatten().map { it.kind }.toSet(),
        )
    }

    @Test
    fun aTamperedCatalogueFailsVerification() {
        val bytes = TestCatalogue.bytes
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte()
        try {
            TestCatalogue.load(bytes = bytes)
            fail("expected a verification failure")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.contains("failed verification"))
        }
    }

    @Test
    fun aCatalogueNeedingANewerAppIsRejected() {
        // minAppVersion in the repository catalogue is at least 1, so app version 0 is "too old".
        try {
            TestCatalogue.load(appVersionCode = 0)
            fail("expected a minAppVersion failure")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.contains("needs app version"))
        }
    }
}
