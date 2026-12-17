package io.openshm.patcher

import io.openshm.patcher.data.HttpsCatalogueFetcher
import io.openshm.patcher.data.LibreWristHttp
import io.openshm.patcher.device.LogLinkStatus
import io.openshm.patcher.device.logs.CaptureWindow
import io.openshm.patcher.device.logs.DeviceLogRunner
import io.openshm.patcher.device.logs.DeviceLogSource
import io.openshm.patcher.device.logs.ExportOptions
import io.openshm.patcher.device.logs.HealthLineFilter
import io.openshm.patcher.device.logs.LogBuffer
import io.openshm.patcher.device.logs.LogExport
import io.openshm.patcher.device.logs.LogRedactor
import io.openshm.patcher.device.logs.LogRetention
import io.openshm.patcher.device.logs.LogSession
import io.openshm.patcher.device.logs.LogShellResult
import io.openshm.patcher.device.logs.PackageTargets
import io.openshm.patcher.device.logs.RunnerListener
import io.openshm.patcher.ui.screens.selftest.hidePackagePrefix
import java.io.ByteArrayOutputStream
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element

private const val PREFIX = "io.openshm.ub674e4"

/** Lines as logcat `threadtime` prints them. */
private fun line(tag: String, message: String, pid: Int = 4321) = "12-13 10:22:33.456  $pid  $pid I $tag: $message"

class HealthLineFilterTest {
    @Test fun knownHealthLinesAreRecognised() {
        val health = listOf(
            line("EcgAdapter", "stats: n=5000 min=-0.512 max=1.204 mean=0.0012 rms=0.210 mV (baseline=0.001)"),
            line("EcgAdapter", "beats: hr=[71,72,70] min=70 max=72 polarity=+3/-0 peak=+1.100/-0.200 mV"),
            line("SpO2Adapter", "GET_DATA 1700000000000..1700030000000 -> 3 event(s)"),
            line("SpO2Adapter", "night-event: 02:13:00 SLEEPING"),
            line("SpO2Adapter", "night: window 2026-12-12 23:01..07:12"),
            line("ApneaTestDriver", "sent sleep_state 2 (sleep_time 1700000000000) to x"),
            line("SpO2Adapter", "stats: valid 812/900 s, median R 0.612 (swap=false), stored 812 s"),
            line("SpO2Adapter", "orientation: median R 1.420 over 60 s, swapping red/IR (swap=true)"),
            line("BpAdapter", "stats: n=1500 min=120 max=4012 mean=2011.5 adc abnormal=0/1500"),
            // The opt-in raw PPG wire dump (PpgWireDump) is a health signal: every line of its tag.
            line("PpgWire", "wire #0 ts=1700000000123 m=3 [0] i=182734 f=0.0 l=182734"),
            line("PpgWire", "first dumped batch: n=25"),
            // The #42 green probe's statistics are health data too.
            line("GreenProbe", "PPG_CONTINUOUS[GREEN] green: n=100 min=-5 max=5 mean=0.0 st={-1:100} mad=3.00"),
            line("GreenProbe", "PPG_ON_DEMAND[GREEN] green: n=100 min=-5 max=5 mean=0.0 st={-1:100} mad=3.00"),
            // IhrnAdapter logs under the shared watch-mod tag.
            line("ShmInterop", "single: ts=1700000000123 green=182734 wrist=true motion=false agc=12"),
            line("ShmInterop", "window: n=500 green min/med/max=170000/182000/190000 |a| median=4100 counts rate=25.0 Hz"),
            "spo2-journal $PREFIX.shealthmonitors 2026-12-13 02:13:00.000 SLEEPING",
        )
        for (l in health) assertTrue(l, HealthLineFilter.isHealth(l))
    }

    @Test fun otherLinesAreKept() {
        val kept = listOf(
            line("EcgAdapter", "tracker armed"),
            line("EcgAdapter", "start: sink=x ctx=y"),
            line("SpO2Adapter", "start: PPG tracker yielded to y"),
            line("ShmInterop", "first event 812 ms after register (count 1)"),
            line("ShmInterop", "trackers armed (PPG_GREEN, ACCELEROMETER) in 40 ms"),
            line("GreenProbe", "PPG_CONTINUOUS[GREEN] armed"),
            line("GreenProbe", "PPG_CONTINUOUS[GREEN] onError SDK_POLICY_ERROR"),
            // The standalone test's start and end lines carry no values, only counts.
            line("GreenProbe", "PPG_CONTINUOUS[GREEN] standalone 1700000000123 start"),
            line("GreenProbe", "PPG_CONTINUOUS[GREEN] standalone 1700000000123 done: n=500 st={0:480,-1:20}"),
            line("GreenProbe", "PPG_CONTINUOUS[GREEN] standalone 1700000000123 failed: SDK_POLICY_ERROR"),
            line("GreenProbe", "PPG_ON_DEMAND[GREEN] standalone 1700000000123 start"),
            line("GreenProbe", "PPG_ON_DEMAND[GREEN] standalone 1700000000123 done: n=500 st={0:480,-1:20}"),
            line("GreenProbe", "PPG_ON_DEMAND[GREEN] standalone 1700000000123 failed: SDK_POLICY_ERROR"),
            line("BpAdapter", "tracker armed"),
            line("ActivityManager", "Start proc 1234:$PREFIX.shealthmonitors"),
            "spo2-journal: no night journal found; $PREFIX.shealthmonitors: empty (exit 1)",
            "--------- beginning of main",
        )
        for (l in kept) assertFalse(l, HealthLineFilter.isHealth(l))
    }
}

class LogRedactorTest {
    private val redactor = LogRedactor(PREFIX)

    @Test
    fun bridgeDiagnosticsAndOtherAppsConnectingLinesStayReadable() {
        val kept = listOf(
            line("SHMBridgeComms", "rfcomm: identity unavailable: KeyStoreException"),
            line("SHMBridge", "rfcomm: no BT manager: java.lang.NullPointerException"),
            line("SHMBridge", "rfcomm: session: java.io.IOException: closed"),
            line("SHMBridge", "rfcomm: phone authenticated (secure)"),
            line("WifiService", "connecting with network id 5"),
        )
        for (l in kept) assertEquals(l, redactor.redact(l))
        assertTrue(redactor.redact(line("SHMBridge", "rfcomm: Ana's S24: java.io.IOException: refused")).contains("rfcomm: <device>: java.io.IOException"))
        assertTrue(redactor.redact(line("SHMBridge", "status=connecting Ana's S24")).endsWith("status=connecting <device>"))
    }

    @Test fun personalDetailsAreAbsentAfterRedaction() {
        val secrets = mapOf(
            "pairing code" to line("AdbPair", "pairing code: 482913 accepted"),
            "fingerprint" to line("Cert", "sha256=AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89"),
            "MAC" to line("Bluetooth", "bonded device 4C:A1:61:0B:3E:7F state=12"),
            "IPv4" to line("Adb", "connected to 192.168.1.37:41235"),
            "IPv6" to line("Net", "addr fe80::1c2b:3aff:fe4d:5e6f%wlan0 up"),
            "IPv6 full" to line("Net", "addr 2001:0db8:85a3:0000:0000:8a2e:0370:7334 up"),
            "email" to line("Accounts", "account added: jane.doe@gmail.com"),
            "notification" to line("shmbridge", "notif/post id=7 pkg=com.whatsapp android.title=Mum, android.text=Call me when you land}"),
            "serial" to line("Props", "ro.serialno=R5CT3051ABX"),
            "adb service" to line("Mdns", "found adb-R5CT3051ABX-Lk8s2f._adb-tls-connect._tcp"),
            "token" to line("Auth", "bearer 9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"),
            "prefix" to line("ActivityManager", "Start proc 1234:$PREFIX.shealthmonitors/u0a123"),
        )
        val forbidden = listOf(
            "482913", "AB:CD:EF:01:23", "4C:A1:61:0B:3E", "192.168.1.37", "fe80::1c2b", "2001:0db8", "jane.doe@gmail.com",
            "Mum", "Call me when you land", "R5CT3051ABX", "9f86d081884c7d659a2f", PREFIX,
        )
        for ((what, raw) in secrets) {
            val out = redactor.redact(raw)
            for (f in forbidden) assertFalse("$what still holds $f: $out", out.contains(f))
            assertTrue("$what lost the timestamp: $out", out.startsWith("12-13 10:22:33.456  4321  4321 I "))
        }
        assertTrue(redactor.redact(secrets.getValue("MAC")).contains("xx:xx:xx:xx:xx:7F"))
        assertTrue(redactor.redact(secrets.getValue("prefix")).contains("<prefix>.shealthmonitors"))
    }

    @Test fun bluetoothDeviceNamesAreHidden() {
        val name = "Ana Pérez's Galaxy Watch6 (A1B2)"
        val lines = listOf(
            line("SHMBridge", "rfcomm: ready with $name (legacy, not secured)"),
            line("SHMBridge", "rfcomm: $name: java.io.IOException: read failed"),
            line("SHMBridge", "rfcomm: $name: no bridge service (IOException)"),
            line("SHMBridge", "rfcomm: $name: TLS peer key mismatch (SSLException)"),
            line("SHMBridge", "rfcomm: TLS with $name (secure RFCOMM)"),
            line("SHMBridge", "status=connecting $name (legacy)"),
            line("SHMBridge", "status=connecting $name"),
            line("SHMBridge", "status=linked ($name, insecure)"),
            line("ShmComms", "link up: TLS/RFCOMM $name (secure)"),
            line("ShmComms", "link up: RFCOMM $name (legacy)"),
            line("ShmComms", "debug bt: $name tipo=2 uuids=null"),
        )
        for (l in lines) {
            val out = redactor.redact(l)
            assertFalse("still holds the name: $out", out.contains("Ana") || out.contains("Watch6"))
            assertTrue(out, out.contains("<device>"))
        }
        assertTrue(redactor.redact(lines[7]).endsWith("status=linked (<device>, insecure)"))
        assertEquals(line("SHMBridge", "rfcomm: TLS with <device> (secure RFCOMM)"), redactor.redact(lines[4]))
    }

    @Test fun ordinaryLinesAreLeftAlone() {
        val ordinary = listOf(
            line("EcgAdapter", "tracker armed"),
            line("ActivityManager", "Process com.samsung.android.wear.shealth (pid 1234) has died: fg TOP"),
            line("Watch", "exit code 0, took 1500 ms"),
            "--------- beginning of main",
            line("Version", "SM-L320 · Android 15"),
            line("HealthTracking", "connecting to the sensor service"),
            line("SHMBridge", "rfcomm: listening (secure)"),
        )
        for (l in ordinary) assertEquals(l, redactor.redact(l))
    }

    @Test fun aMissingOrTinyPrefixIsNotUsed() {
        assertEquals(line("A", "io.x"), LogRedactor(null).redact(line("A", "io.x")))
        assertEquals(line("A", "io.x"), LogRedactor("io").redact(line("A", "io.x")))
    }

    @Test fun theReportPreviewHidesThePrefix() {
        assertEquals("pkg <prefix>.shealthmonitors\n", hidePackagePrefix("pkg $PREFIX.shealthmonitors\n", PREFIX))
        assertEquals("pkg a.b\n", hidePackagePrefix("pkg a.b\n", ""))
    }
}

class PrivacyExportTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun sections(): List<LogExport.Section> {
        val watch = tmp.newFile("watch.txt").apply {
            writeText(
                listOf(
                    line("EcgAdapter", "tracker armed"),
                    line("EcgAdapter", "stats: n=5000 min=-0.5 max=1.2 mean=0.001 rms=0.2 mV (baseline=0.0)"),
                    "spo2-journal $PREFIX.shealthmonitors 2026-12-13 02:13:00.000 SLEEPING",
                    line("Adb", "connected to 192.168.1.37:41235"),
                ).joinToString("\n", postfix = "\n"),
            )
        }
        val phone = tmp.newFile("phone.txt").apply {
            writeText(line("shmbridge", "notif/post id=7 pkg=$PREFIX.alarm android.title=Mum, android.text=Call me}") + "\n")
        }
        return listOf(LogExport.Section("WATCH", "SM-L320 · Android 15", watch), LogExport.Section("PHONE", "Pixel 8 · Android 16", phone))
    }

    @Test fun anExportWithoutHealthAndWithRedactionHoldsNeither() {
        val out = ByteArrayOutputStream()
        LogExport.write(out, LogExport.header("1.0", 0L, 7L), sections(), ExportOptions(includeHealth = false, redactor = LogRedactor(PREFIX)))
        val text = out.toString(Charsets.UTF_8)
        for (f in listOf("stats:", "spo2-journal", "192.168.1.37", PREFIX, "Mum", "Call me")) assertFalse("$f in:\n$text", text.contains(f))
        assertTrue(text.contains("tracker armed"))
        assertTrue(text.contains("SM-L320 · Android 15"))
        assertTrue(text.contains("<ip>:41235"))
    }

    @Test fun theDefaultWriteStaysRaw() {
        val out = ByteArrayOutputStream()
        LogExport.write(out, LogExport.header("1.0", 0L, 7L), sections())
        assertTrue(out.toString(Charsets.UTF_8).contains("stats:"))
    }

    @Test fun thePreviewShowsBothEndsAndCountsWhatWillBeWritten() {
        val big = tmp.newFile("big.txt").apply { writeText((1..50).joinToString("\n", postfix = "\n") { line("App", "line $it") }) }
        val preview = LogExport.preview(listOf(LogExport.Section("WATCH", null, big)), ExportOptions.RAW, edge = 5).single()
        assertEquals(50L, preview.lineCount)
        assertEquals(5, preview.head.size)
        assertTrue(preview.head.first().endsWith("line 1"))
        assertTrue(preview.tail.last().endsWith("line 50"))
        val filtered = LogExport.preview(sections(), ExportOptions(false, null)).first()
        assertEquals(2L, filtered.lineCount)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CaptureWindowTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun thirtyMinutesThenExtensionsUpToFourHours() {
        val start = 1_000_000L
        var deadline = CaptureWindow.deadline(start)
        assertEquals(start + 30 * 60_000L, deadline)
        var extensions = 0
        while (CaptureWindow.canExtend(start, deadline)) {
            deadline = CaptureWindow.extended(start, deadline)
            extensions++
        }
        assertEquals(7, extensions)
        assertEquals(start + 4 * 60 * 60_000L, deadline)
        assertEquals(deadline, CaptureWindow.extended(start, deadline))
        assertEquals(0L, CaptureWindow.remaining(deadline, deadline + 5))
    }

    @Test fun aRecordingStopsAtItsDeadlineAndAnExtensionCounts() = runTest {
        val start = currentTime
        var deadline = CaptureWindow.deadline(start)
        var ended = -1L
        backgroundScope.launch {
            CaptureWindow.awaitDeadline({ currentTime }, { deadline })
            ended = currentTime
        }
        advanceTimeBy(20 * 60_000L)
        deadline = CaptureWindow.extended(start, deadline)
        advanceTimeBy(30 * 60_000L)
        runCurrent()
        assertEquals(-1L, ended)
        advanceTimeBy(10 * 60_000L + 1_000)
        runCurrent()
        assertEquals(start + 60 * 60_000L, ended)
    }

    /** A stopped (cancelled) recording writes nothing more, and deleting the logs removes the file. */
    @Test fun stoppingEndsTheCaptureAndDeleteRemovesTheTempFile() = runTest {
        val file = File(tmp.root, "device-logs/watch.txt")
        val buffer = LogBuffer(file, now = { currentTime })
        val session = object : LogSession {
            override suspend fun shell(command: String) = when {
                command.startsWith("pm list") -> LogShellResult(0, "package:$PREFIX.shealthmonitors uid:10123\n")
                else -> LogShellResult(1, "")
            }

            override suspend fun stream(command: String, onLine: (String) -> Unit) {
                var n = 0
                while (true) {
                    onLine(line("App", "tick ${n++}"))
                    delay(1_000)
                }
            }

            override fun close() = Unit
        }
        val source = object : DeviceLogSource {
            override suspend fun connect(): LogSession = session
            override fun reset() = Unit
        }
        val listener = object : RunnerListener {
            override fun status(status: LogLinkStatus) = Unit
            override fun label(label: String?) = Unit
            override fun packages(packages: List<String>) = Unit
        }
        val runner = DeviceLogRunner(
            source, { PackageTargets(setOf("$PREFIX.shealthmonitors"), emptyList()) }, HealthLineFilter.filtering(buffer), listener, readJournal = false,
        )
        val deadline = CaptureWindow.deadline(currentTime)
        val job = launch {
            val capture = launch { runner.run() }
            CaptureWindow.awaitDeadline({ currentTime }, { deadline })
            capture.cancel()
        }
        advanceTimeBy(CaptureWindow.INITIAL_MS + 1_000)
        runCurrent()
        assertTrue(job.isCompleted)
        val count = buffer.lineCount
        assertTrue(count > 0)
        advanceTimeBy(60 * 60_000L)
        runCurrent()
        assertEquals("nothing is written after the stop", count, buffer.lineCount)
        buffer.flush()
        assertTrue(file.isFile)
        buffer.clear()
        assertFalse(file.exists())
    }

    @Test fun logsExpireTwentyFourHoursAfterTheRecordingEnded() {
        val dir = tmp.newFolder("device-logs")
        val now = 10L * 24 * 60 * 60_000
        val watch = File(dir, "watch.txt").apply { writeText("x\n"); setLastModified(now - CaptureWindow.RETENTION_MS + 60_000) }
        val phone = File(dir, "phone.txt").apply { writeText("y\n"); setLastModified(now - CaptureWindow.RETENTION_MS - 60_000) }
        assertFalse("the newest file is younger than 24 h", LogRetention.purgeExpired(dir, now, capturing = false))
        watch.setLastModified(now - CaptureWindow.RETENTION_MS - 1_000)
        assertFalse("never while recording", LogRetention.purgeExpired(dir, now, capturing = true))
        assertTrue(LogRetention.purgeExpired(dir, now, capturing = false))
        assertFalse(watch.exists())
        assertFalse(phone.exists())
        assertFalse(LogRetention.purgeExpired(dir, now, capturing = false))
    }

    @Test fun theNextDeletionIsDueTwentyFourHoursAfterTheNewestFile() {
        val dir = tmp.newFolder("device-logs-due")
        val now = 10L * 24 * 60 * 60_000
        assertEquals("nothing to delete", null, LogRetention.dueIn(dir, now, capturing = false))
        File(dir, "watch.txt").apply { writeText("x\n"); setLastModified(now - 60 * 60_000) }
        File(dir, "phone.txt").apply { writeText("y\n"); setLastModified(now - 5 * 60 * 60_000) }
        assertEquals(CaptureWindow.RETENTION_MS - 60 * 60_000, LogRetention.dueIn(dir, now, capturing = false))
        assertEquals("the end of a recording schedules it", null, LogRetention.dueIn(dir, now, capturing = true))
        assertEquals(0L, LogRetention.dueIn(dir, now + CaptureWindow.RETENTION_MS, capturing = false))
    }
}

class NetworkPrivacyTest {
    @Test fun ownRequestsSendOnlyTheAppNameAndVersion() {
        assertEquals(mapOf("User-Agent" to "LibreWrist/1.2.3"), LibreWristHttp.headers("1.2.3"))
        assertEquals("LibreWrist/1.2.3", LibreWristHttp.userAgent("1.2.3"))
        // The catalogue fetcher is built with exactly these headers.
        val fetcher = HttpsCatalogueFetcher(LibreWristHttp.headers("1.2.3"))
        val field = HttpsCatalogueFetcher::class.java.getDeclaredField("headers").apply { isAccessible = true }
        assertEquals(mapOf("User-Agent" to "LibreWrist/1.2.3"), field.get(fetcher))
    }

    @Test fun theCatalogueAndUpdateChecksUseTheAppUserAgent() {
        val src = File("src/main/kotlin/io/openshm/patcher")
        assertTrue(File(src, "data/CatalogueUpdates.kt").readText().contains("HttpsCatalogueFetcher(LibreWristHttp.headers())"))
        assertTrue(File(src, "update/AppUpdateBackground.kt").readText().contains("LibreWristHttp.headers()"))
        assertTrue(File(src, "data/AppUpdateDownloader.kt").readText().contains("LibreWristHttp.userAgent()"))
    }

    @Test fun backupRulesIncludeOnlySetupXml() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/xml/data_extraction_rules.xml"))
        val root = doc.documentElement
        val sections = listOf("cloud-backup", "device-transfer")
        for (name in sections) {
            val section = root.getElementsByTagName(name).item(0) as Element
            val rules = (0 until section.childNodes.length).mapNotNull { section.childNodes.item(it) as? Element }
            assertEquals(name, listOf("include sharedpref setup.xml"), rules.map { "${it.tagName} ${it.getAttribute("domain")} ${it.getAttribute("path")}" })
        }
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""))
    }
}
