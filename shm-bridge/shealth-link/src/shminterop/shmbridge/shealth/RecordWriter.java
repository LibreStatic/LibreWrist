package shminterop.shmbridge.shealth;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.os.Handler;
import android.util.Log;

import com.samsung.android.sdk.healthdata.HealthData;
import com.samsung.android.sdk.healthdata.HealthDataResolver;
import com.samsung.android.sdk.healthdata.HealthDataStore;
import com.samsung.android.sdk.healthdata.HealthDevice;
import com.samsung.android.sdk.healthdata.HealthDeviceManager;
import com.samsung.android.sdk.healthdata.HealthResultHolder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes link records into the Health+ store. Generic: every type-specific decision (data type
 * names, fields, uuids) is made by the phone bridge. A record is
 * {@code {key, rows:[row...]}}; a row is
 * {@code {t: data type, u: datauuid, k?: datauuid property, l: {long fields}, d: {double}, f: {float},
 * i: {int}, s: {string}}}; {@code k} names the datauuid property for a type that inherits it
 * ({@code <declaring type>.datauuid}), default {@code datauuid}.
 *
 * <p>Rows carry deterministic datauuids, so a record is idempotent: rows whose uuid is already
 * stored are skipped, the rest are inserted, and the key is accepted once every row of the
 * record is stored. All rows are attributed to the companion device registered with the seed
 * {@link #DEVICE_SEED}.</p>
 *
 * <p>A record with {@code "analyze": "sleep"} holds a sleep session (a
 * {@code com.samsung.health.sleep} row plus its {@code sleep_stage} rows). Once such a record is
 * newly stored, the app's own sleep analysis is queued for the device ({@link #SLEEP_SCHEDULER}),
 * which computes the sleep score and refreshes the sleep views exactly as for a Samsung watch.
 * A record with {@code "analyze": "steps"} holds per-minute pedometer rows; once one is newly
 * stored, the Steps day summaries of the last 29 days are rebuilt ({@link #PEDOMETER_SERVICE}).</p>
 */
final class RecordWriter {
    static final String TAG = LinkReceiver.TAG;
    static final String DEVICE_SEED = "shminterop.shmbridge.watch";
    static final int STATUS_SUCCESSFUL = 1;
    /**
     * Obfuscated Health+ class whose {@code static e(Context, String wearableUuid)} enqueues
     * SleepAnalysisWorker; pinned by the catalogue pattern {@code shealth-link-symbols}, so a new
     * app version fails the build instead of this call failing on the device.
     */
    static final String SLEEP_SCHEDULER = "ne10";
    /** Rebuilds the Steps day summaries; it only sees a new device once its source list refreshed. */
    static final String PEDOMETER_SERVICE =
            "com.samsung.android.app.shealth.tracker.pedometer.service.PedometerCombinedDataIntentService";
    static final String PEDOMETER_ACTION = "com.samsung.android.app.shealth.tracker.pedometer.action.";
    static final String WEBSYNC_DATA_UPDATED = "com.samsung.android.app.shealth.intent.action.WEBSYNC_DATA_UPDATED";
    /** The source list refreshes 200 ms after the first row of a new device (DATASOURCE_UPDATED). */
    static final long SOURCE_REFRESH_MS = 1000;

    private final Context ctx;
    private final HealthDataStore store;
    private final HealthDataResolver resolver;
    private final Field uuidField;

    RecordWriter(Context ctx, HealthDataStore store, Handler handler) throws ReflectiveOperationException {
        this.ctx = ctx;
        this.store = store;
        this.resolver = new HealthDataResolver(store, handler);
        // HealthData has no public setter for its datauuid; without it nothing is idempotent,
        // so a missing field must fail the whole write.
        this.uuidField = HealthData.class.getDeclaredField("mUuid");
        uuidField.setAccessible(true);
    }

    /** @return the keys of the records that are fully stored */
    JSONArray writeAll(JSONArray records) {
        String device = deviceUuid();
        JSONArray accepted = new JSONArray();
        int failed = 0;
        boolean sleepAdded = false, stepsAdded = false;
        for (int k = 0; k < records.length(); k++) {
            JSONObject rec = records.optJSONObject(k);
            String key = rec == null ? null : rec.optString("key", null);
            if (key == null) {
                failed++;
                continue;
            }
            try {
                int added = write(rec.getJSONArray("rows"), device);
                accepted.put(key);
                if (added > 0 && "sleep".equals(rec.optString("analyze"))) sleepAdded = true;
                if (added > 0 && "steps".equals(rec.optString("analyze"))) stepsAdded = true;
            } catch (Exception e) {
                failed++;
                Log.w(TAG, "record " + key + ": " + e.getClass().getSimpleName() + " " + e.getMessage());
            }
        }
        Log.i(TAG, "records " + records.length() + ", accepted " + accepted.length() + ", failed " + failed);
        if (sleepAdded) requestSleepAnalysis(device);
        if (stepsAdded) requestStepSummary();
        return accepted;
    }

    private void requestStepSummary() {
        try {
            Thread.sleep(SOURCE_REFRESH_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            ctx.startService(new Intent(PEDOMETER_ACTION + "UPDATE_EDITABLE_COMBINED_DATA")
                    .setClassName(ctx, PEDOMETER_SERVICE));
            Log.i(TAG, "step summary rebuild started");
        } catch (RuntimeException e) {
            // Background start not allowed: the running PedometerService takes the same request as
            // a broadcast (its receiver is registered at runtime, so this is lost if it is not running;
            // the next record or the app's own refresh picks the rows up).
            ctx.sendBroadcast(new Intent(WEBSYNC_DATA_UPDATED).setPackage(ctx.getPackageName()));
            Log.i(TAG, "step summary rebuild requested by broadcast (" + e.getClass().getSimpleName() + ")");
        }
    }

    private void requestSleepAnalysis(String device) {
        try {
            Class.forName(SLEEP_SCHEDULER, true, ctx.getClassLoader())
                    .getMethod("e", Context.class, String.class)
                    .invoke(null, ctx, device);
            Log.i(TAG, "sleep analysis queued");
        } catch (Throwable t) {
            Log.e(TAG, "sleep analysis not queued: " + t.getClass().getSimpleName());
        }
    }

    private String deviceUuid() {
        HealthDeviceManager devices = new HealthDeviceManager(store);
        HealthDevice device = devices.getDeviceBySeed(DEVICE_SEED);
        if (device != null) return device.getUuid();
        String uuid = devices.registerDevice(new HealthDevice.Builder()
                .setDeviceSeed(DEVICE_SEED)
                .setManufacturer("Samsung")
                .setModel("SM-R920")
                .setCustomName("Galaxy Watch")
                .setGroup(HealthDevice.GROUP_COMPANION)
                .build());
        Log.i(TAG, "registered companion device " + uuid);
        return uuid;
    }

    /**
     * Inserts the rows of one record that are not stored yet, one request per data type, in order.
     * @return the number of rows inserted (0 when the record was already stored)
     */
    private int write(JSONArray rows, String device) throws Exception {
        Map<String, List<JSONObject>> byType = new LinkedHashMap<>();
        int added = 0;
        for (int r = 0; r < rows.length(); r++) {
            JSONObject row = rows.getJSONObject(r);
            String t = row.getString("t");
            List<JSONObject> list = byType.get(t);
            if (list == null) byType.put(t, list = new ArrayList<>());
            list.add(row);
        }
        for (Map.Entry<String, List<JSONObject>> e : byType.entrySet()) {
            String type = e.getKey();
            List<JSONObject> list = e.getValue();
            List<String> uuids = new ArrayList<>();
            for (JSONObject row : list) uuids.add(row.getString("u"));
            Set<String> stored = storedUuids(type, list.get(0).optString("k", "datauuid"), uuids);
            HealthDataResolver.InsertRequest req = new HealthDataResolver.InsertRequest.Builder()
                    .setDataType(type).build();
            int n = 0;
            for (JSONObject row : list) {
                if (stored.contains(row.getString("u"))) continue;
                req.addHealthData(toHealthData(row, device));
                n++;
            }
            if (n == 0) continue;
            HealthResultHolder.BaseResult res = resolver.insert(req).await();
            if (res.getStatus() != STATUS_SUCCESSFUL || res.getCount() != n) {
                throw new IllegalStateException(type + " insert status " + res.getStatus()
                        + " count " + res.getCount() + "/" + n);
            }
            added += n;
        }
        return added;
    }

    private Set<String> storedUuids(String type, String uuidProperty, List<String> uuids) {
        Set<String> out = new HashSet<>();
        HealthDataResolver.ReadRequest req = new HealthDataResolver.ReadRequest.Builder()
                .setDataType(type)
                .setProperties(new String[] {uuidProperty})
                // Filter.in checks the runtime array type: an Object[] is rejected.
                .setFilter(HealthDataResolver.Filter.in(uuidProperty, uuids.toArray(new String[0])))
                .build();
        HealthDataResolver.ReadResult res = resolver.read(req).await();
        try {
            Cursor c = res.getResultCursor();
            if (c != null) {
                int col = c.getColumnIndex(uuidProperty);
                if (col < 0) col = 0;
                while (c.moveToNext()) out.add(c.getString(col));
            }
        } finally {
            res.close();
        }
        return out;
    }

    private HealthData toHealthData(JSONObject row, String device) throws Exception {
        HealthData data = new HealthData();
        uuidField.set(data, row.getString("u"));
        data.setSourceDevice(device);
        JSONObject o;
        if ((o = row.optJSONObject("l")) != null) for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            data.putLong(k, o.getLong(k));
        }
        if ((o = row.optJSONObject("d")) != null) for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            data.putDouble(k, o.getDouble(k));
        }
        if ((o = row.optJSONObject("f")) != null) for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            data.putFloat(k, (float) o.getDouble(k));
        }
        if ((o = row.optJSONObject("i")) != null) for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            data.putInt(k, o.getInt(k));
        }
        if ((o = row.optJSONObject("s")) != null) for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            data.putString(k, o.getString(k));
        }
        return data;
    }
}
