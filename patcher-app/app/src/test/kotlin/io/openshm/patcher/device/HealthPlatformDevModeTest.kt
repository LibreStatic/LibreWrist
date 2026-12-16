package io.openshm.patcher.device

import io.openshm.patcher.TestCatalogue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthPlatformDevModeTest {
    private val platform = TestCatalogue.load().platform.healthPlatform

    @Test
    fun healthPlatformInFrontWhenItsActivityIsTopResumed() {
        val out = "    topResumedActivity=ActivityRecord{201713073 u0 " +
            "com.samsung.android.service.health/.wear.settings.home.SettingsMainActivity t8364}\n"
        assertTrue(HealthPlatformDevMode.isHealthPlatformInFront(out, platform))
    }

    @Test
    fun otherAppsInFrontAreIgnored() {
        val out = "    topResumedActivity=ActivityRecord{232446917 u0 " +
            "com.samsung.android.mediacontroller/.view.control.MediaControlActivity t8365}\n"
        assertFalse(HealthPlatformDevMode.isHealthPlatformInFront(out, platform))
        assertFalse(HealthPlatformDevMode.isHealthPlatformInFront("", platform))
    }

    @Test
    fun similarlyNamedPackagesDoNotCount() {
        val out = "topResumedActivity=ActivityRecord{1 u0 com.samsung.android.service.healthx/.Main t1}"
        assertFalse(HealthPlatformDevMode.isHealthPlatformInFront(out, platform))
    }

    @Test
    fun frontActivityReadFromTopResumed() {
        val out = "    topResumedActivity=ActivityRecord{232446917 u0 " +
            "com.samsung.android.mediacontroller/.view.control.MediaControlActivity t8365}\n"
        assertEquals(
            "com.samsung.android.mediacontroller/.view.control.MediaControlActivity",
            HealthPlatformDevMode.parseTopResumed(out),
        )
        assertNull(HealthPlatformDevMode.parseTopResumed(""))
    }

    @Test
    fun devModeShownAndTitleFoundByViewId() {
        val screen = HealthPlatformDevMode.parseSettingsScreen(TOP_ON, platform)
        assertTrue(screen.devModeShown)
        assertEquals(224 to 43, screen.titleCenter)
    }

    @Test
    fun devModeOffWhenTheSubtitleIsMissingOrHidden() {
        val missing = HealthPlatformDevMode.parseSettingsScreen(TOP_ON.replace(SUBTITLE_LINE, ""), platform)
        assertFalse(missing.devModeShown)
        assertEquals(224 to 43, missing.titleCenter)
        val gone = HealthPlatformDevMode.parseSettingsScreen(TOP_ON.replace("V.ED..... ........ 170", "G.ED..... ........ 170"), platform)
        assertFalse(gone.devModeShown)
    }

    @Test
    fun titleCentreAddsTheParentsOffsets() {
        val shifted = TOP_ON.replace("0,0-450,450 #1020002 android:id/content", "10,20-460,470 #1020002 android:id/content")
        assertEquals(234 to 63, HealthPlatformDevMode.parseSettingsScreen(shifted, platform).titleCenter)
    }

    @Test
    fun otherActivitiesTitlesAreIgnored() {
        val screen = HealthPlatformDevMode.parseSettingsScreen(OTHER_ACTIVITY, platform)
        assertFalse(screen.devModeShown)
        assertNull(screen.titleCenter)
    }

    @Test
    fun emptyOutputReadsAsEmptyScreen() {
        val screen = HealthPlatformDevMode.parseSettingsScreen("", platform)
        assertFalse(screen.devModeShown)
        assertNull(screen.titleCenter)
    }

    @Test
    fun versionNameIsTheFirstVersionNameLine() {
        val out = "Packages:\n  Package [com.samsung.android.service.health] (1):\n    versionCode=180000700\n" +
            "    versionName=1.8.00.07\n    splits=[base]\n    versionName=9.9\n"
        assertEquals("1.8.00.07", HealthPlatformDevMode.parseVersionName(out))
    }

    @Test
    fun versionNameMissingIsNull() {
        assertNull(HealthPlatformDevMode.parseVersionName("Unable to find package: x\n"))
        assertNull(HealthPlatformDevMode.parseVersionName("    versionName=\n"))
        assertNull(HealthPlatformDevMode.parseVersionName(""))
    }

    @Test
    fun describeListsOnlyTheHealthPlatformViews() {
        val lines = HealthPlatformDevMode.describeSettingsScreen(TOP_ON, platform)
        assertEquals(
            listOf(
                "0 V FrameLayout android:id/content 0,0-450,450",
                "1 V TextView app:id/title 102,0-347,87",
                "1 V TextView app:id/dev_mode_subtitle 170,87-279,117",
                "1 V TextView app:id/current_version 46,348-408,385",
            ),
            lines,
        )
    }

    @Test
    fun describeShowsHiddenViewsAndMissingIdsAndAbsoluteBounds() {
        val dump = "  ACTIVITY com.samsung.android.service.health/.Main 2 pid=3\n" +
            "    View Hierarchy:\n" +
            "        android.widget.FrameLayout{d V.E...... ........ 10,20-460,470 #1020002 android:id/content}\n" +
            "          android.widget.LinearLayout{e GFE...... ........ 5,6-50,60}\n" +
            "            androidx.appcompat.widget.AppCompatRadioButton{f I.ED..... ........ 1,2-3,4 #7f0a0001 app:id/on}\n"
        assertEquals(
            listOf(
                "0 V FrameLayout android:id/content 10,20-460,470",
                "1 G LinearLayout - 15,26-60,80",
                "2 I AppCompatRadioButton app:id/on 16,28-18,30",
            ),
            HealthPlatformDevMode.describeSettingsScreen(dump, platform),
        )
    }

    @Test
    fun describeIgnoresOtherActivitiesAndEmptyInput() {
        assertTrue(HealthPlatformDevMode.describeSettingsScreen(OTHER_ACTIVITY, platform).isEmpty())
        assertTrue(HealthPlatformDevMode.describeSettingsScreen("", platform).isEmpty())
    }

    @Test
    fun describeIsCappedWithAMoreEntry() {
        val max = HealthPlatformDevMode.MAX_DESCRIBED_VIEWS
        val dump = "  ACTIVITY com.samsung.android.service.health/.Main 2 pid=3\n" +
            "        android.widget.FrameLayout{d V.E...... ........ 0,0-450,450 #1020002 android:id/content}\n" +
            (1..(max + 4)).joinToString("") { "          android.widget.TextView{e V.ED..... ........ 0,0-1,1 #7f0a0001 app:id/v$it}\n" }
        val lines = HealthPlatformDevMode.describeSettingsScreen(dump, platform)
        assertEquals(max + 1, lines.size)
        assertEquals("\u2026 5 more", lines.last())
    }

    private companion object {
        const val SUBTITLE_LINE = "          android.widget.TextView{54b4675 V.ED..... ........ 170,87-279,117 #7f0a0098 app:id/dev_mode_subtitle}\n"
        const val OTHER_ACTIVITY = "TASK 1 id=2\n" +
            "  ACTIVITY com.android.settings/.Settings 1 pid=2\n" +
            "    View Hierarchy:\n" +
            "      DecorView@1[Settings]\n" +
            "        android.widget.FrameLayout{a V.E...... ........ 0,0-450,450 #1020002 android:id/content}\n" +
            "          android.widget.TextView{b VFED..C.. ........ 102,0-347,87 #1020016 android:id/title}\n" +
            "          android.widget.TextView{c V.ED..... ........ 170,87-279,117 #7f0a0098 app:id/dev_mode_subtitle}\n"
        const val TOP_ON = OTHER_ACTIVITY +
            "TASK 2 id=3\n" +
            "  ACTIVITY com.samsung.android.service.health/.wear.settings.home.SettingsMainActivity 2 pid=3\n" +
            "    View Hierarchy:\n" +
            "      DecorView@2[SettingsMainActivity]\n" +
            "        android.widget.FrameLayout{d V.E...... ........ 0,0-450,450 #1020002 android:id/content}\n" +
            "          android.widget.TextView{d64d9ac VFED..C.. ........ 102,0-347,87 #7f0a019c app:id/title}\n" +
            SUBTITLE_LINE +
            "          android.widget.TextView{e V.ED..... ........ 46,348-408,385 #7f0a0090 app:id/current_version}\n"
    }
}
