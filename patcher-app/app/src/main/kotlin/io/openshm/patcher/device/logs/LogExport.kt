package io.openshm.patcher.device.logs

import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** The combined export: a header, then the watch log, then the phone log. */
object LogExport {
    const val NOT_CONNECTED = "(not connected — no lines captured)"

    class Section(val title: String, val label: String?, val file: File?)

    fun fileName(nowMillis: Long, zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).apply { timeZone = zone }.format(Date(nowMillis))
            .let { "openshm-logs-$it.txt" }

    fun header(versionName: String, nowMillis: Long, catalogueSerial: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val date = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT).apply { timeZone = zone }.format(Date(nowMillis))
        return "LibreWrist $versionName — device logs\nExported: $date\nCatalogue serial: $catalogueSerial\n"
    }

    /** Writes [header] and every section to [out]; file contents are copied as a stream, never loaded whole. */
    fun write(out: OutputStream, header: String, sections: List<Section>) = write(out, header, sections, ExportOptions.RAW)

    /**
     * Like [write], but every captured line goes through [options] first: health lines are dropped when
     * they are not included, and personal details are hidden when redaction is on. Streams line by line.
     */
    fun write(out: OutputStream, header: String, sections: List<Section>, options: ExportOptions) {
        out.write(header.toByteArray(Charsets.UTF_8))
        val writer = out.bufferedWriter(Charsets.UTF_8)
        for (section in sections) {
            writer.write("\n===== ${section.title} (${section.label ?: "unknown"}) =====\n")
            val file = section.file?.takeIf { it.isFile && it.length() > 0 }
            if (file == null) {
                writer.write("$NOT_CONNECTED\n")
            } else if (options == ExportOptions.RAW) {
                writer.flush()
                file.inputStream().use { it.copyTo(out) }
            } else {
                file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line -> options.apply(line)?.let { writer.write(it); writer.write("\n") } }
                }
            }
        }
        writer.flush()
        out.flush()
    }

    /** What the review sheet shows of one section: the first and last lines after [ExportOptions.apply], and how many lines there are. */
    class SectionPreview(val title: String, val label: String?, val head: List<String>, val tail: List<String>, val lineCount: Long)

    /** Reads [sections] once, keeping [edge] lines at each end, for the export review. */
    fun preview(sections: List<Section>, options: ExportOptions, edge: Int = PREVIEW_EDGE): List<SectionPreview> = sections.map { section ->
        val head = ArrayList<String>()
        val tail = ArrayDeque<String>()
        var count = 0L
        section.file?.takeIf { it.isFile }?.bufferedReader(Charsets.UTF_8)?.useLines { lines ->
            lines.forEach { raw ->
                val line = options.apply(raw) ?: return@forEach
                count++
                if (head.size < edge) {
                    head += line
                } else {
                    tail.addLast(line)
                    if (tail.size > edge) tail.removeFirst()
                }
            }
        }
        SectionPreview(section.title, section.label, head, tail.toList(), count)
    }

    const val PREVIEW_EDGE = 500
}

/** How an export treats each line: [includeHealth] keeps health lines, [redactor] (when set) hides personal details. */
data class ExportOptions(val includeHealth: Boolean, val redactor: LogRedactor?) {
    /** The line as it goes out, or null when it is left out. */
    fun apply(line: String): String? {
        if (!includeHealth && HealthLineFilter.isHealth(line)) return null
        return redactor?.redact(line) ?: line
    }

    companion object {
        /** Everything as captured (the behaviour of the plain [LogExport.write]). */
        val RAW = ExportOptions(includeHealth = true, redactor = null)
    }
}
