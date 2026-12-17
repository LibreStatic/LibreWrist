package shminterop.shmbridge.phone;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A derived health record in a neutral shape (no Samsung field names). {@link ShealthForwarder}
 * is the one place that turns it into the wire format for Health+. Pure Java.
 *
 * <p>Fields by type: HR {@code bpm} (mean), {@code min}, {@code max}, {@code samples}; STEPS
 * {@code count} (block total) and {@code min<k>} (steps in minute k of the block, only minutes with
 * steps); SLEEP {@code durationMin}, {@code awakeMin}, {@code lightMin}, {@code deepMin},
 * {@code remMin} (and {@link #stages}).</p>
 */
final class HealthRecord {

    enum Type { HR, STEPS, SLEEP }

    final Type type;
    final String key;
    final long startMs, endMs;
    final Map<String, Double> fields;
    final List<SleepStager.Span> stages;

    HealthRecord(Type type, String key, long startMs, long endMs, Map<String, Double> fields,
                 List<SleepStager.Span> stages) {
        this.type = type;
        this.key = key;
        this.startMs = startMs;
        this.endMs = endMs;
        this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        this.stages = stages == null ? Collections.<SleepStager.Span>emptyList()
                : Collections.unmodifiableList(stages);
    }

    @Override public String toString() {
        return key + " [" + startMs / 60000 + "," + endMs / 60000 + ") " + fields;
    }
}
