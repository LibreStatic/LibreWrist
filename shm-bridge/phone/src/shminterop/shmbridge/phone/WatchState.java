package shminterop.shmbridge.phone;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.Arrays;

/**
 * Identity of the emulated watch and its capability JSON (docs/shealth-watch-link.md). Pure Java:
 * persistence goes through {@link Store} (SharedPreferences in the app).
 *
 * <p>The ids are made once and kept. The Bluetooth MAC is the real address of the watch the
 * bridge is linked to over RFCOMM, remembered from the last link: Health+ drops registered devices
 * that are not bonded, so no MAC is ever made up and nothing is registered without one.</p>
 */
final class WatchState {

    /** String key/value storage. */
    interface Store {
        String get(String key);
        void put(String key, String value);
    }

    static final String K_DEVICE_ID = "device_id";
    static final String K_CONNECTION_ID = "connection_id";
    static final String K_MAC = "mac";

    static final String CAPABILITY_TYPE = "com.samsung.shealth.RESPONSE_CAPABILITY";
    /**
     * The model is fixed: the doc does not say whether Health+ checks a model allowlist on the
     * registration path, so the real Bluetooth name goes into {@code bluetooth_name} only.
     */
    static final String MODEL_NAME = "Galaxy Watch";
    static final String MODEL_NUMBER = "SM-R000";

    private final Store store;
    private final Supplier<String> idGen;

    WatchState(Store store) {
        this(store, () -> UUID.randomUUID().toString());
    }

    WatchState(Store store, Supplier<String> idGen) {
        this.store = store;
        this.idGen = idGen;
    }

    synchronized String deviceId() { return stable(K_DEVICE_ID); }

    synchronized String connectionId() { return stable(K_CONNECTION_ID); }

    private String stable(String key) {
        String v = store.get(key);
        if (v == null || v.isEmpty()) {
            v = idGen.get();
            store.put(key, v);
        }
        return v;
    }

    /** Upper-case MAC of the last linked watch; null when none is known. */
    synchronized String mac() {
        String m = normalizeMac(store.get(K_MAC));
        return m;
    }

    /** Remembers the MAC of the watch on the link; ignores anything that is not a MAC. */
    synchronized boolean rememberMac(String mac) {
        String m = normalizeMac(mac);
        if (m == null) return false;
        if (!m.equals(store.get(K_MAC))) store.put(K_MAC, m);
        return true;
    }

    /** Upper-case colon form of a valid MAC, null otherwise (the all-zero address counts as none). */
    static String normalizeMac(String mac) {
        if (mac == null) return null;
        String m = mac.trim().toUpperCase(Locale.ROOT);
        if (!m.matches("([0-9A-F]{2}:){5}[0-9A-F]{2}")) return null;
        if (m.equals("00:00:00:00:00:00")) return null;
        return m;
    }

    /** Data types the phone pushes to the watch: the periodization schedule and program. */
    /**
     * Tables the phone sends in its SYNC_DATA. Health+ reads every value of request_data_manifest as
     * a JSON object with an int "duration" (days); a plain string throws inside its marking-table
     * thread and the sync then fails with an empty manifest list. Only the keys of 2way_data are read.
     */
    private static Map<String, Object> syncTables() {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("com.samsung.shealth.exercise.periodization_training_schedule", syncDuration());
        t.put("com.samsung.shealth.exercise.periodization_training_program", syncDuration());
        return t;
    }

    private static Map<String, Object> syncDuration() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("duration", 30L);
        return d;
    }

    /**
     * The capability JSON, or null when no watch MAC is known (nothing is registered then).
     *
     * @param bluetoothName real Bluetooth name of the watch; null or empty for the model name
     */
    synchronized String capabilityJson(String bluetoothName) {
        String mac = mac();
        if (mac == null) return null;
        Map<String, Object> wm = new LinkedHashMap<>();
        wm.put("message_support", Boolean.TRUE);
        wm.put("message_version", 5.03);
        wm.put("message_compression", Boolean.FALSE);
        wm.put("message_size", 1024L);
        Map<String, Object> periodization = new LinkedHashMap<>();
        List<Object> types = Arrays.asList((Object) 1002L);
        periodization.put("supported_types", types);
        periodization.put("can_skip_running_test", Boolean.TRUE);
        periodization.put("schedule_version", 1L);
        Map<String, Object> sport = new LinkedHashMap<>();
        // Health+ only sends sport commands (Running coach start, skip) to a watch whose sport
        // feature mentions remote_control_version (a "contains" check on the sub-capability).
        sport.put("remote_control_version", 1L);
        sport.put("periodization_training", periodization);
        Map<String, Object> tracker = new LinkedHashMap<>();
        tracker.put("sport", sport);

        Map<String, Object> c = new LinkedHashMap<>();
        c.put("capability_type", CAPABILITY_TYPE);
        c.put("protocol_version", 4.51);
        c.put("device_id", deviceId());
        c.put("connection_id", connectionId());
        c.put("model_name", MODEL_NAME);
        c.put("model_number", MODEL_NUMBER);
        c.put("device_type", 10032L);
        c.put("device_category", 40001L);
        c.put("device_manufacturer", "Samsung");
        c.put("bluetooth_address", mac);
        c.put("bluetooth_name", bluetoothName == null || bluetoothName.isEmpty() ? MODEL_NAME : bluetoothName);
        c.put("wearable_message", wm);
        c.put("tracker_feature", tracker);
        c.put("data_sync_support", Boolean.TRUE);
        // The phone's SYNC_DATA carries these tables only when they are listed here; the bridge
        // reads the init-test ids from them. INFERRED placement and values (docs/shealth-watch-link.md).
        c.put("request_data_manifest", syncTables());
        c.put("2way_data", syncTables());
        // Keys the doc lists as "may be empty strings".
        c.put("shealth_version", "");
        c.put("compression", "");
        c.put("binning", "");
        // Health+ parses config as JSON (os, os_version); an empty string throws while it reads it.
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("os", "wear_os");
        config.put("os_version", "");
        c.put("config", config);
        return WatchJson.write(c);
    }
}
