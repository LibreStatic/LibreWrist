package shminterop.hsdk;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java encoding and parsing of the Health Tracking Service binder protocol
 * (docs/health-tracking-protocol.md). No Android types: everything goes through
 * {@link WireReader}/{@link WireWriter} so host tests can drive it.
 */
public final class ServiceProtocol {
    private ServiceProtocol() {}

    public static final String SERVICE_PACKAGE = "com.samsung.android.service.health";
    public static final String SERVICE_ACTION =
            "com.samsung.android.service.health.wear.sts.ACTION_SERVICE";
    /** Descriptor of the interface implemented by the service. */
    public static final String SERVICE_DESCRIPTOR =
            "com.samsung.android.service.health.tracking.IClientEventListener";
    /** Descriptor of the callback interface implemented by this client. */
    public static final String LISTENER_DESCRIPTOR =
            "com.samsung.android.service.health.tracking.IServiceEventListener";
    public static final String SERVICE_VALUE_CLASS =
            "com.samsung.android.service.health.tracking.data.ServiceValue";

    public static final String TRACKER_ECG = "ECG";
    /** On-demand PPG tracker type; delivers green/red/IR ADC counts (protocol 4.4). */
    public static final String TRACKER_PPG_ON_DEMAND = "PPG_ON_DEMAND";
    /**
     * Continuous PPG tracker type: the same value layout as PPG_ON_DEMAND (protocol 4.4), but the
     * sensor hub samples at 25 Hz and delivers its buffer in one callback (200 data points about
     * every 8 s, each with its own timestamp), so the CPU may suspend between callbacks. Flush is
     * allowed.
     */
    public static final String TRACKER_PPG_CONTINUOUS = "PPG_CONTINUOUS";
    /** Nominal sample rates of the two PPG tracker types. */
    public static final int PPG_ON_DEMAND_HZ = 100;
    public static final int PPG_CONTINUOUS_HZ = 25;
    /** setPpgType channel name for the green LED (the BP tracker uses only this one). */
    public static final String PPG_TYPE_GREEN = "GREEN";
    /** setPpgType channel names for the red and infrared LEDs (the SpO2 adapter uses these two). */
    public static final String PPG_TYPE_RED = "RED";
    public static final String PPG_TYPE_IR = "IR";
    /**
     * Continuous green PPG tracker (values: green ADC int, status int) and accelerometer tracker
     * (values: x, y, z raw int counts). Both come from the same sensor-hub stream, so samples of
     * one hub event carry the same timestamp (protocol 4.5). Flush is allowed for both.
     */
    public static final String TRACKER_PPG_GREEN = "PPG_GREEN";
    public static final String TRACKER_ACCELEROMETER = "ACCELEROMETER";

    // service transactions
    public static final int TX_CREATE = 1;
    public static final int TX_SET_LISTENER = 2;
    public static final int TX_UNSET_LISTENER = 3;
    public static final int TX_FLUSH = 4;
    public static final int TX_SUPPORTED_TYPES = 5;
    public static final int TX_SET_PPG_TYPE = 8;
    // listener transactions
    public static final int CB_DATA = 1;
    public static final int CB_ERROR = 2;
    public static final int CB_FLUSH = 3;

    static final int VAL_PARCELABLE = 4;
    static final int MAX_POINTS = 100000;
    static final int MAX_VALUES = 64;
    static final float MV_UNAVAILABLE = -9999.0f;

    /** Receives the decoded listener callbacks. */
    public interface EventSink {
        void onBatch(EcgBatch batch);
        void onError(HealthError error);
        /** The batch did not match the documented layout and was dropped. */
        void onMalformed(String reason);
    }

    /** Receives the decoded PPG listener callbacks (same transaction codes, PPG data layout). */
    public interface PpgSink {
        void onBatch(PpgBatch batch);
        void onError(HealthError error);
        /** The batch did not match the documented layout and was dropped. */
        void onMalformed(String reason);
        /**
         * Whether this listener's data points may go to the armed {@link PpgWireDump}. Only the BP
         * tracker's do: the dump budget belongs to its measurement, and other PPG trackers of the
         * app (the apnea recording, the #42 green probe) share this parser.
         */
        default boolean wireDump() { return false; }
    }

    /** Receives the decoded ACCELEROMETER listener callbacks (same transaction codes). */
    public interface AccelSink {
        void onBatch(AccelBatch batch);
        void onError(HealthError error);
        /** The batch did not match the documented layout and was dropped. */
        void onMalformed(String reason);
    }

    /** Nominal sample rate of a PPG tracker type (PPG_ON_DEMAND_HZ for any type but the continuous one). */
    public static int ppgSampleRateHz(String trackerType) {
        return TRACKER_PPG_CONTINUOUS.equals(trackerType) ? PPG_CONTINUOUS_HZ : PPG_ON_DEMAND_HZ;
    }

    /**
     * The first tracker type of {@code preferred} that the service lists in {@code supported}
     * (the code 5 reply), or null when none is.
     */
    public static String pickTrackerType(List<String> supported, List<String> preferred) {
        if (supported == null || preferred == null) return null;
        for (String t : preferred) {
            if (supported.contains(t)) return t;
        }
        return null;
    }

    // ------------------------------------------------------------- requests

    /** Code 5: no arguments after the interface token. */
    public static void writeSupportedTypesRequest(WireWriter w) {
        w.writeInterfaceToken(SERVICE_DESCRIPTOR);
    }

    /** Code 1 for a tracker without user profile and exercise type. */
    public static void writeCreateRequest(WireWriter w, String appId, String trackerType) {
        w.writeInterfaceToken(SERVICE_DESCRIPTOR);
        w.writeString(appId);
        w.writeString(trackerType);
        w.writeInt(0);        // TrackerUserProfile: null marker
        w.writeString(null);  // exerciseType
    }

    /** Code 2. */
    public static void writeSetListenerRequest(WireWriter w, String appId, String trackerType,
                                               Object listenerBinder) {
        w.writeInterfaceToken(SERVICE_DESCRIPTOR);
        w.writeString(appId);
        w.writeString(trackerType);
        w.writeStrongBinder(listenerBinder);
    }

    /** Code 3. */
    public static void writeUnsetListenerRequest(WireWriter w, String appId, String trackerType) {
        w.writeInterfaceToken(SERVICE_DESCRIPTOR);
        w.writeString(appId);
        w.writeString(trackerType);
    }

    /**
     * Code 8 setPpgType: selects the LED channels of a PPG tracker type. The request must precede
     * code 2: the service applies the channels only when it (re)registers the tracker's sensor.
     */
    public static void writeSetPpgTypeRequest(WireWriter w, String appId, String trackerType,
                                              List<String> ppgTypes) {
        w.writeInterfaceToken(SERVICE_DESCRIPTOR);
        w.writeString(appId);
        w.writeString(trackerType);
        writeStringList(w, ppgTypes);
    }

    /** Code 4: asks the hub to deliver what it has batched. Allowed for PPG_GREEN and ACCELEROMETER. */
    public static void writeFlushRequest(WireWriter w, String appId, String trackerType) {
        w.writeInterfaceToken(SERVICE_DESCRIPTOR);
        w.writeString(appId);
        w.writeString(trackerType);
    }

    /** Reply of code 5 (after the exception header): int count (-1 = null) then the strings. */
    public static List<String> readStringList(WireReader r) {
        int n = r.readInt();
        List<String> out = new ArrayList<String>();
        if (n < 0) return out;
        if (n > MAX_POINTS) throw new WireFormatException("string list too long: " + n);
        for (int i = 0; i < n; i++) out.add(r.readString());
        return out;
    }

    /**
     * Service-side string list encoding: int count (-1 = null) then the strings; the same
     * createStringArrayList layout as {@link #readStringList} reads.
     */
    public static void writeStringList(WireWriter w, List<String> values) {
        if (values == null) {
            w.writeInt(-1);
            return;
        }
        w.writeInt(values.size());
        for (String value : values) w.writeString(value);
    }

    // ------------------------------------------------------------- callbacks

    /**
     * Decodes one listener transaction (the interface token is already consumed).
     * Never throws for malformed data; reports it through {@link EventSink#onMalformed}.
     *
     * @param hasLengthField true when the writer runs on API 33+ (length int after the Parcelable tag)
     */
    public static void handleEvent(int code, WireReader data, boolean hasLengthField, EventSink sink) {
        switch (code) {
            case CB_DATA:
                EcgBatch batch;
                try {
                    batch = parseBatch(data, hasLengthField);
                } catch (WireFormatException e) {
                    sink.onMalformed(e.getMessage());
                    return;
                }
                if (batch != null) sink.onBatch(batch);
                break;
            case CB_ERROR:
                sink.onError(HealthError.fromWireCode(data.readInt()));
                break;
            default: // CB_FLUSH is never sent for ECG; ignore anything unknown
                break;
        }
    }

    /**
     * {@link #handleEvent} for a PPG tracker registration: same callback codes, but CB_DATA carries
     * the PPG value layout (protocol 4.4).
     *
     * @param hasLengthField true when the writer runs on API 33+ (length int after the Parcelable tag)
     */
    public static void handlePpgEvent(int code, WireReader data, boolean hasLengthField, PpgSink sink) {
        switch (code) {
            case CB_DATA:
                PpgBatch batch;
                try {
                    batch = parsePpgBatch(data, hasLengthField, sink.wireDump());
                } catch (WireFormatException e) {
                    sink.onMalformed(e.getMessage());
                    return;
                }
                if (batch != null) sink.onBatch(batch);
                break;
            case CB_ERROR:
                sink.onError(HealthError.fromWireCode(data.readInt()));
                break;
            default: // onFlushCompleted: nothing to do; ignore the rest
                break;
        }
    }

    /**
     * {@link #handleEvent} for an ACCELEROMETER tracker registration: same callback codes,
     * CB_DATA carries the accelerometer value layout (protocol 4.5).
     *
     * @param hasLengthField true when the writer runs on API 33+ (length int after the Parcelable tag)
     */
    public static void handleAccelEvent(int code, WireReader data, boolean hasLengthField, AccelSink sink) {
        switch (code) {
            case CB_DATA:
                AccelBatch batch;
                try {
                    batch = parseAccelBatch(data, hasLengthField);
                } catch (WireFormatException e) {
                    sink.onMalformed(e.getMessage());
                    return;
                }
                if (batch != null) sink.onBatch(batch);
                break;
            case CB_ERROR:
                sink.onError(HealthError.fromWireCode(data.readInt()));
                break;
            default: // onFlushCompleted carries nothing the client needs; ignore the rest
                break;
        }
    }

    /**
     * Parses an {@code onDataUpdated} payload (protocol 4.5, 4.1 framing).
     *
     * @return the batch, or null when the list is null (-1), empty, or has no usable sample
     * @throws WireFormatException when the layout cannot be followed
     */
    public static AccelBatch parseAccelBatch(WireReader r, boolean hasLengthField) {
        int n = r.readInt();
        if (n <= 0) return null;
        if (n > MAX_POINTS) throw new WireFormatException("too many data points: " + n);

        List<AccelSample> samples = new ArrayList<AccelSample>(n);
        for (int i = 0; i < n; i++) {
            if (r.dataAvail() <= 0) throw new WireFormatException("truncated at data point " + i);
            if (r.readInt() == 0) continue; // null element
            long ts = r.readLong();
            int m = r.readInt();
            if (m < 0) continue;            // null value list
            if (m > MAX_VALUES) throw new WireFormatException("too many values: " + m);

            boolean[] ok = new boolean[m];
            int[] ints = new int[m];
            float[] floats = new float[m];
            for (int k = 0; k < m; k++) {
                readValueElement(r, hasLengthField, ok, ints, floats, k);
            }

            // Positions 0..2 = x, y, z as integer fields; a point lacking any axis is not usable.
            if (m < 3 || !ok[0] || !ok[1] || !ok[2]) continue;
            samples.add(new AccelSample(ts, ints[0], ints[1], ints[2]));
        }
        if (samples.isEmpty()) return null;
        return new AccelBatch(samples.toArray(new AccelSample[0]));
    }

    /**
     * Parses an {@code onDataUpdated} payload (protocol 4.1/4.2).
     *
     * @return the batch, or null when the list is null (-1), empty, or has no usable sample
     * @throws WireFormatException when the layout cannot be followed
     */
    public static EcgBatch parseBatch(WireReader r, boolean hasLengthField) {
        int n = r.readInt();
        if (n <= 0) return null;
        if (n > MAX_POINTS) throw new WireFormatException("too many data points: " + n);

        List<EcgSample> samples = new ArrayList<EcgSample>(n);
        int lead = EcgBatch.ABSENT;
        int seq = EcgBatch.ABSENT;
        float maxTh = Float.NaN;
        float minTh = Float.NaN;

        for (int i = 0; i < n; i++) {
            if (r.dataAvail() <= 0) throw new WireFormatException("truncated at data point " + i);
            if (r.readInt() == 0) continue; // null element
            long ts = r.readLong();
            int m = r.readInt();
            if (m < 0) continue;            // null value list
            if (m > MAX_VALUES) throw new WireFormatException("too many values: " + m);

            boolean[] ok = new boolean[m];
            int[] ints = new int[m];
            float[] floats = new float[m];
            for (int k = 0; k < m; k++) {
                readValueElement(r, hasLengthField, ok, ints, floats, k);
            }

            if (m == 0 || !ok[0]) continue; // no mV for this point
            float mv = floats[0];
            samples.add(new EcgSample(ts, mv == MV_UNAVAILABLE ? Float.NaN : mv));

            if (i == 0) { // per-batch fields live only on the first data point
                if (m > 2 && ok[2]) lead = ints[2];
                if (m > 3 && ok[3]) seq = ints[3];
                if (m > 4 && ok[4] && !(ints[4] == -1 && floats[4] == -1.0f)) maxTh = floats[4];
                if (m > 5 && ok[5] && !(ints[5] == -1 && floats[5] == -1.0f)) minTh = floats[5];
            }
        }
        if (samples.isEmpty()) return null;
        return new EcgBatch(samples.toArray(new EcgSample[0]), lead, seq, maxTh, minTh);
    }

    /**
     * Parses an {@code onDataUpdated} payload of a PPG tracker (protocol 4.1 framing, 4.4 value
     * mapping): the green LED ADC count is the integer field of value position 0 and the channel
     * quality the integer field of position 1; the float and long fields are unused.
     *
     * @return the batch, or null when the list is null (-1), empty, or has no usable sample
     * @throws WireFormatException when the layout cannot be followed
     */
    public static PpgBatch parsePpgBatch(WireReader r, boolean hasLengthField) {
        return parsePpgBatch(r, hasLengthField, true);
    }

    /** As {@link #parsePpgBatch(WireReader, boolean)}; {@code dumpAllowed} false keeps the points out of the wire dump. */
    public static PpgBatch parsePpgBatch(WireReader r, boolean hasLengthField, boolean dumpAllowed) {
        int n = r.readInt();
        if (n <= 0) return null;
        if (n > MAX_POINTS) throw new WireFormatException("too many data points: " + n);

        List<PpgSample> samples = new ArrayList<PpgSample>(n);
        for (int i = 0; i < n; i++) {
            if (r.dataAvail() <= 0) throw new WireFormatException("truncated at data point " + i);
            if (r.readInt() == 0) continue; // null element
            long ts = r.readLong();
            int m = r.readInt();
            if (m < 0) continue;            // null value list
            if (m > MAX_VALUES) throw new WireFormatException("too many values: " + m);

            boolean[] ok = new boolean[m];
            int[] ints = new int[m];
            float[] floats = new float[m];
            // Diagnostics only: the long field and skipped classes are kept while the dump is armed.
            boolean dump = dumpAllowed && PpgWireDump.take();
            long[] longs = dump ? new long[m] : null;
            String[] skipped = dump ? new String[m] : null;
            if (dump) PpgWireDump.batchStart(n);
            for (int k = 0; k < m; k++) {
                readValueElement(r, hasLengthField, ok, ints, floats, k, longs, skipped);
            }
            if (dump) PpgWireDump.record(ts, m, ok, ints, floats, longs, skipped);

            if (m == 0 || !ok[0]) continue; // no green sample for this point
            // Absent quality position means no guarantee, the producer's default too.
            int status = m > 1 && ok[1] ? ints[1] : PpgBatch.STATUS_ERROR;
            // Red/IR: positions 2..5 (ADC, status); absent means no data and no guarantee.
            int redAdc = m > 2 && ok[2] ? ints[2] : 0;
            int redStatus = m > 3 && ok[3] ? ints[3] : PpgBatch.STATUS_ERROR;
            int irAdc = m > 4 && ok[4] ? ints[4] : 0;
            int irStatus = m > 5 && ok[5] ? ints[5] : PpgBatch.STATUS_ERROR;
            samples.add(new PpgSample(ts, ints[0], status, redAdc, redStatus, irAdc, irStatus));
        }
        if (samples.isEmpty()) return null;
        return new PpgBatch(samples.toArray(new PpgSample[0]));
    }

    /**
     * Reads one generic-list element (protocol 4.1): fills {@code ok[k]}/{@code ints[k]}/
     * {@code floats[k]} when it is a ServiceValue; unknown Parcelable classes are skipped with the
     * length field, elements without it cannot be skipped and fail the parse.
     */
    private static void readValueElement(WireReader r, boolean hasLengthField,
                                         boolean[] ok, int[] ints, float[] floats, int k) {
        readValueElement(r, hasLengthField, ok, ints, floats, k, null, null);
    }

    private static void readValueElement(WireReader r, boolean hasLengthField,
                                         boolean[] ok, int[] ints, float[] floats, int k,
                                         long[] longs, String[] skipped) {
        int tag = r.readInt();
        if (tag != VAL_PARCELABLE) {
            // Other value types have no length prefix: cannot be skipped.
            throw new WireFormatException("unexpected value tag " + tag);
        }
        int end = -1;
        if (hasLengthField) {
            int len = r.readInt();
            if (len < 0 || len > r.dataAvail()) {
                throw new WireFormatException("bad value length " + len);
            }
            end = r.dataPosition() + len;
        }
        String cls = r.readString();
        if (!SERVICE_VALUE_CLASS.equals(cls)) {
            if (end < 0) throw new WireFormatException("unexpected value class " + cls);
            if (skipped != null) skipped[k] = String.valueOf(cls);
            r.setDataPosition(end); // skip the unknown element
            return;
        }
        ints[k] = r.readInt();
        floats[k] = r.readFloat();
        long l = r.readLong();
        if (longs != null) longs[k] = l;
        ok[k] = true;
        if (end >= 0) r.setDataPosition(end);
    }
}
