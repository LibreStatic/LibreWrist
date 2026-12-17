package shminterop.shmbridge.phone;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.function.LongUnaryOperator;

/**
 * Maps neutral {@link HealthRecord}s to the Health+ link wire format (docs/shealth-local-sync.md,
 * "Health+ writer"). This is the only place that knows Samsung Health data type and field names;
 * the receiver inside Health+ writes the rows as given. Pure Java (no org.json) so it is tested
 * on the JVM.
 *
 * <p>Wire format: a JSON array of {@code {key, analyze?, rows:[{t, u, l, f, i, s}]}}, where
 * {@code t} is the data type, {@code u} the datauuid and {@code l}/{@code f}/{@code i}/{@code s}
 * hold long/float/int/string fields. Datauuids are name-based on the record key and the row
 * index, so a record resent after a lost answer maps to the same rows.</p>
 *
 * <p>Health+ names a property by its plain name only in the data type that declares it; a type
 * that imports another one (the pedometer type imports {@code step_count}) sees the inherited
 * properties, the datauuid included, as {@code <declaring type>.<name>}. Such rows carry the
 * datauuid property name in {@code k} (default {@code datauuid}).</p>
 */
final class ShealthMapping {

    static final String HEART_RATE = "com.samsung.health.heart_rate";
    /** What the Steps day summary reads for a watch source: one row per minute, version 4. */
    static final String PEDOMETER_STEPS = "com.samsung.shealth.tracker.pedometer_step_count";
    /** Imported by {@link #PEDOMETER_STEPS}; prefix of the inherited property names. */
    static final String STEP_COUNT = "com.samsung.health.step_count.";
    static final String SLEEP = "com.samsung.health.sleep";
    static final String SLEEP_STAGE = "com.samsung.health.sleep_stage";

    static final int PEDOMETER_VERSION = 4;
    /** Estimates for the mandatory distance/calorie columns (no height or weight on the watch). */
    static final double STRIDE_M = 0.7, KCAL_PER_STEP = 0.04;
    /** Active time per step, for the duration column. */
    static final int MS_PER_STEP = 500;

    static final int STAGE_AWAKE = 40001, STAGE_LIGHT = 40002, STAGE_DEEP = 40003, STAGE_REM = 40004;

    static final long MIN_MS = 60_000L;

    private final LongUnaryOperator tzOffsetMs;

    ShealthMapping() {
        this(t -> TimeZone.getDefault().getOffset(t));
    }

    ShealthMapping(LongUnaryOperator tzOffsetMs) {
        this.tzOffsetMs = tzOffsetMs;
    }

    static String uuid(String key, int row) {
        return UUID.nameUUIDFromBytes(("shmbridge/" + key + "/" + row).getBytes(StandardCharsets.UTF_8)).toString();
    }

    static int stageCode(SleepStager.Stage s) {
        switch (s) {
            case AWAKE: return STAGE_AWAKE;
            case DEEP: return STAGE_DEEP;
            case REM: return STAGE_REM;
            default: return STAGE_LIGHT;
        }
    }

    String toWire(List<HealthRecord> records) {
        StringBuilder sb = new StringBuilder("[");
        for (int k = 0; k < records.size(); k++) {
            if (k > 0) sb.append(',');
            record(sb, records.get(k));
        }
        return sb.append(']').toString();
    }

    private void record(StringBuilder sb, HealthRecord r) {
        sb.append("{\"key\":").append(str(r.key));
        List<String> rows = new ArrayList<>();
        switch (r.type) {
            case HR: {
                float bpm = (float) num(r, "bpm");
                rows.add(row(HEART_RATE, uuid(r.key, 0), r.startMs, r.endMs,
                        "\"heart_rate\":" + bpm + ",\"min\":" + (float) num(r, "min") + ",\"max\":" + (float) num(r, "max"),
                        "\"heart_beat_count\":" + Math.round(num(r, "samples")), null));
                break;
            }
            case STEPS: {
                sb.append(",\"analyze\":\"steps\"");
                long block = r.startMs - Math.floorMod(r.startMs, (long) HealthRecords.BLOCK_MIN * MIN_MS);
                for (int k = 0; k < HealthRecords.BLOCK_MIN; k++) {
                    Double v = r.fields.get("min" + k);
                    if (v == null || v <= 0) continue;
                    long n = Math.round(v);
                    long start = block + k * MIN_MS;
                    rows.add(row(PEDOMETER_STEPS, STEP_COUNT, uuid(r.key, k), start, start + MIN_MS - 1,
                            q("distance") + (float) (n * STRIDE_M) + "," + q("calorie") + (float) (n * KCAL_PER_STEP),
                            q("count") + n + ",\"walk_step\":" + n + ",\"run_step\":0,\"duration\":"
                                    + Math.min(MIN_MS, n * MS_PER_STEP) + ",\"version_code\":" + PEDOMETER_VERSION,
                            null));
                }
                if (rows.isEmpty()) throw new IllegalArgumentException(r.key + ": no minutes");
                break;
            }
            case SLEEP: {
                sb.append(",\"analyze\":\"sleep\"");
                String sleepId = uuid(r.key, 0);
                rows.add(row(SLEEP, sleepId, r.startMs, r.endMs, null, null, null));
                int i = 1;
                for (SleepStager.Span s : r.stages) {
                    rows.add(row(SLEEP_STAGE, uuid(r.key, i++), s.startMs, s.endMs, null,
                            "\"stage\":" + stageCode(s.stage), "\"sleep_id\":" + str(sleepId)));
                }
                break;
            }
            default:
                throw new IllegalArgumentException("type " + r.type);
        }
        sb.append(",\"rows\":[").append(String.join(",", rows)).append("]}");
    }

    private String row(String type, String uuid, long start, long end, String floats, String ints, String strings) {
        return row(type, "", uuid, start, end, floats, ints, strings);
    }

    /** @param inherited prefix of the properties {@code type} imports ("" when it declares them) */
    private String row(String type, String inherited, String uuid, long start, long end,
                       String floats, String ints, String strings) {
        StringBuilder sb = new StringBuilder("{\"t\":").append(str(type)).append(",\"u\":").append(str(uuid));
        if (!inherited.isEmpty()) sb.append(",\"k\":").append(str(inherited + "datauuid"));
        sb.append(",\"l\":{").append(str(inherited + "start_time")).append(':').append(start)
                .append(',').append(str(inherited + "end_time")).append(':').append(end)
                .append(',').append(str(inherited + "time_offset")).append(':')
                .append(tzOffsetMs.applyAsLong(start)).append('}');
        if (floats != null) sb.append(",\"f\":{").append(floats).append('}');
        if (ints != null) sb.append(",\"i\":{").append(ints).append('}');
        if (strings != null) sb.append(",\"s\":{").append(strings).append('}');
        return sb.append('}').toString();
    }

    /** JSON key of a {@link #STEP_COUNT} property, with the colon. */
    private static String q(String name) {
        return "\"" + STEP_COUNT + name + "\":";
    }

    private static double num(HealthRecord r, String field) {
        Double v = r.fields.get(field);
        if (v == null || v.isNaN() || v.isInfinite()) throw new IllegalArgumentException(r.key + ": " + field);
        return v;
    }

    /** JSON string literal; keys and uuids are ASCII, but escape anyway. */
    private static String str(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }
}
