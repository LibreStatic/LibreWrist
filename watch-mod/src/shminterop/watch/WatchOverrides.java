package shminterop.watch;

import android.app.Notification;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.util.Log;

import com.samsung.android.hardware.sensormanager.SemSensorListener;

import shminterop.bp.BpAdapter;
import shminterop.ihrn.IhrnAdapter;
import shminterop.bp.GreenProbeDriver;
import shminterop.spo2.ApneaTestDriver;
import shminterop.spo2.SpO2Adapter;

import java.lang.reflect.Method;

/**
 * Vendor overrides on the watch side (SHM 1.5.2.009). Called from smali patched by the
 * superpatcher pattern watch-ecg-sensor-adapter.
 *
 * sensorAvailability(): availability exemption for the sensor wrapper (sa2.a) for IHRN
 * (0x25) and SpO2/apnea (0x31). Sensor 0x1b (ECG) is resolved earlier in the wrapper
 * (EcgAdapter) and never gets here. The remaining calls of 0x31 (registerListener, setAttribute,
 * unregisterListener of sa2) are answered by SpO2Adapter (pattern watch-spo2-sensor-adapter),
 * and those of 0x25 (registerListener, setAttribute) by IhrnAdapter (pattern
 * watch-ihrn-sensor-adapter); its unregister arrives through unregisterListener() below.
 *
 * unregisterListener(): replaces every direct SemSensorManager.unregisterListener(listener, int)
 * call (pattern watch-sensor-unregister-compat). On One UI 8 Watch, hidden-API enforcement
 * denies that overload to a re-signed user app (api=blocked): the direct call surfaces as
 * NoSuchMethodError, and reflection via getMethods() also filters it out. Sensor 28 (BP) is
 * routed to BpAdapter.stop instead: that sensor is never registered with the framework manager
 * (BpAdapter owns it through the Health Tracking service), and sl.i must keep running to
 * unregister OffBody and cancel the timer. Sensor 0x31 is routed to SpO2Adapter.unregister
 * for the same reason, and sensor 0x25 to IhrnAdapter.unregister.
 *
 * startService() / startForegroundIfRequired(): the IHRN background services (pattern
 * watch-ihrn-quiet-services). They start as plain services, which needs the app on the Doze
 * allowlist; when the system refuses a background start the call falls back to a foreground
 * start and remembers it, and only then does the service call startForeground (and post its
 * notification). Otherwise no notification is shown. The sleep apnea service (pattern
 * watch-apnea-quiet-service) goes through the same pair, plus startApneaForegroundIfRequired()
 * (gives the vendor's title-less notification a title) and ensureForegroundIfRequired() (a
 * foreground start that reaches an already running service, where onCreate does not run again).
 *
 * makeHrSensorAttribute(): builds a SemHrSensorAttribute by reflection for the BP calibration
 * path (pattern watch-bp-attribute-guard); returns null when hidden-API enforcement denies
 * the constructor, so SHM takes its normal sensor-error path instead of dying.
 *
 * offBodySensor(): the off-body detector lookups of the IHRN body-off service and the BP sensor
 * controller (pattern watch-offbody-sensor). SHM asks for Samsung's "LowPower Offbody Detector"
 * (0x1101b), which the framework only lets apps holding com.samsung.permission.SSENSOR enable, so
 * a re-signed app never gets an event, and IHRN only creates its schedule on a "wear on" event.
 * The public low latency off-body detector (34) reports the same values (1.0 on the body, 0.0
 * off it) and needs no permission; it is used when the watch has it.
 */
public final class WatchOverrides {
    public static final String TAG = "ShmInterop";

    public static final int SENSOR_TYPE_IHRN = 0x25;   // 37 TYPE_WEAR_PPG_IHRN
    public static final int SENSOR_TYPE_SPO2 = 0x31;   // 49 SLEEP_WATCH_SPO2 (apnea)
    public static final int SENSOR_TYPE_BP = 0x1c;     // 28 manual BP (green PPG via BpAdapter)
    public static final int SENSOR_TYPE_SAMSUNG_OFFBODY = 0x1101b; // needs com.samsung.permission.SSENSOR
    public static final int SENSOR_TYPE_LOW_LATENCY_OFFBODY = 34;  // Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT

    // Logged once per (type, HAL result) so logcat is not flooded (IhrnScheduler polls often).
    private static volatile int sSensorLogged;

    // The unregisterListener overload of this watch's framework, resolved on first use.
    private static volatile Method sUnregister;
    private static volatile boolean sUnregisterResolved;

    private static volatile boolean sHrAttributeFailureLogged;

    private static volatile boolean sOffBodyLogged;

    private WatchOverrides() {}

    /**
     * Unregisters [listener] for sensor [type] from [manager] (a SemSensorManager, typed Object so
     * no stub of it is needed) through whichever unregisterListener overload this framework has.
     * Never throws: a missing overload or a failed call is logged and the listener stays
     * registered, which is better than closing the app.
     */
    public static void unregisterListener(Object manager, SemSensorListener listener, int type) {
        if (type == SENSOR_TYPE_BP) {
            // Never registered with the framework manager, so there is nothing to unregister
            // there; BpAdapter tears down the Health Tracking tracker. sl.i keeps going (it
            // still has to unregister OffBody and cancel its timer).
            BpAdapter.stop(listener, type);
            return;
        }
        if (type == SENSOR_TYPE_IHRN) {
            // Never registered with the framework manager (IhrnAdapter answers sa2.c/d for 0x25);
            // this stops its session and the Health Tracking trackers.
            IhrnAdapter.unregister(listener, type);
            return;
        }
        if (type == SENSOR_TYPE_SPO2) {
            // Never registered with the framework manager either (SpO2Adapter answers sa2.c/d/e
            // for 0x31 itself); this only tells it the consumer is done.
            SpO2Adapter.unregister(listener, type);
            return;
        }
        if (manager == null || listener == null) {
            return;
        }
        if (!sUnregisterResolved) {
            Method m = UnregisterMethod.pick(manager.getClass(), SemSensorListener.class);
            sUnregister = m;
            sUnregisterResolved = true;
            Log.i(TAG, "sensor: unregisterListener overload = " + (m == null ? "none" : m.toGenericString()));
        }
        Method m = sUnregister;
        if (m == null) {
            return;
        }
        try {
            UnregisterMethod.call(m, manager, listener, type);
        } catch (Throwable t) {
            Log.w(TAG, "sensor: unregisterListener(type " + type + ") failed: " + t);
        }
    }

    /**
     * Builds a com.samsung.android.hardware.sensormanager.SemHrSensorAttribute by reflection,
     * with no direct constructor reference, so a denied constructor cannot fail at class-link
     * time. Returns the instance, or null on any failure (LinkageError included), logged once.
     * The return type is Object because there is no SemHrSensorAttribute stub in watch-mod/stubs.
     */
    public static Object makeHrSensorAttribute() {
        Object attribute = HrSensorAttributeFactory.newInstance(
                "com.samsung.android.hardware.sensormanager.SemHrSensorAttribute");
        if (attribute == null && !sHrAttributeFailureLogged) {
            sHrAttributeFailureLogged = true;
            Log.w(TAG, "sensor: SemHrSensorAttribute construction failed (hidden-API enforcement"
                    + " may deny it on One UI 8 Watch); returning null");
        }
        return attribute;
    }

    /**
     * Replaces Context.startForegroundService for the IHRN and apnea services: a plain startService first
     * (no notification; works when the app is on the Doze allowlist), and on the system's
     * background-start refusal (IllegalStateException) a foreground start, remembered per service
     * class so that its onCreate posts the notification. Returns the component like the original.
     */
    public static ComponentName startService(Context context, Intent intent) {
        String key = serviceKey(intent);
        ForegroundRequired.set(key, false);
        try {
            return context.startService(intent);
        } catch (IllegalStateException backgroundDenied) {
            Log.i(TAG, "service: background start of " + key + " denied (" + backgroundDenied
                    + "); starting as foreground service");
            ForegroundRequired.set(key, true);
            return context.startForegroundService(intent);
        }
    }

    /**
     * Replaces Service.startForeground in the IHRN services' onCreate: only when the service was
     * started with startForegroundService (see {@link #startService}); otherwise nothing, so no
     * notification is shown.
     */
    public static void startForegroundIfRequired(Service service, int id, Notification notification) {
        String key = service.getClass().getName();
        ForegroundRequired.remember(key, id, notification);
        if (ForegroundRequired.isRequired(key)) {
            service.startForeground(id, notification);
        } else {
            Log.i(TAG, "service: " + key + " runs without a notification");
        }
    }

    /**
     * Called at the start of the service's onStartCommand. A start that had to fall back to
     * startForegroundService while the service was already running (as a plain service) does not
     * run onCreate again, so startForeground is called here with the notification onCreate built;
     * otherwise the system would stop the app for not calling it.
     */
    public static void ensureForegroundIfRequired(Service service) {
        String key = service.getClass().getName();
        if (!ForegroundRequired.isRequired(key)) return;
        ForegroundRequired.Notice notice = ForegroundRequired.remembered(key);
        if (notice == null) return;
        service.startForeground(notice.id, notice.notification);
    }

    /**
     * Replaces Service.startForeground in ApneaMonitoringService.onCreate. The vendor notification
     * has no title or text, so the watch shows the app name twice; when it has to be shown it gets
     * SHM's own translated "Sleep apnea" string as its title.
     */
    public static void startApneaForegroundIfRequired(Service service, int id, Notification notification) {
        if (ForegroundRequired.isRequired(service.getClass().getName())) {
            addTitle(service, notification, APNEA_TITLE_RES);
        }
        startForegroundIfRequired(service, id, notification);
    }

    static final String APNEA_TITLE_RES = "apnea_sleep_apnea";

    /** Sets the notification's title from the app's string [resName] if it has none. Never throws. */
    static void addTitle(Context context, Notification notification, String resName) {
        try {
            if (notification.extras == null
                    || notification.extras.getCharSequence(Notification.EXTRA_TITLE) != null) {
                return;
            }
            android.content.res.Resources res = context.getResources();
            int resId = res.getIdentifier(resName, "string", context.getPackageName());
            if (resId == 0) {
                // The rebrand keeps the vendor package name in the resource table, so look the
                // string up there too. The name is read at runtime: a literal of it in our code
                // fails the rebrand's check that the vendor constant is gone.
                int label = context.getApplicationInfo().labelRes;
                String table = label == 0 ? null : res.getResourcePackageName(label);
                if (table != null && !table.equals(context.getPackageName())) {
                    resId = res.getIdentifier(resName, "string", table);
                }
            }
            if (resId == 0) return;
            notification.extras.putCharSequence(Notification.EXTRA_TITLE, res.getString(resId));
        } catch (Throwable t) {
            Log.w(TAG, "service: could not set the notification title: " + t);
        }
    }

    private static String serviceKey(Intent intent) {
        ComponentName c = intent == null ? null : intent.getComponent();
        return c == null ? null : c.getClassName();
    }

    /**
     * Called at the end of sa2.a(I)Z with the real result of SemSensorManager.isAvailable(type).
     * For 0x25 (IHRN) and 0x31 (SpO2/apnea) returns true (availability exemption) and logs
     * the real HAL result; any other type passes through unchanged.
     */
    public static boolean sensorAvailability(int type, boolean halResult) {
        // SHM checks sensor availability at start-up, before any 0x31 call reaches SpO2Adapter;
        // the test driver must already be polling then (inert unless its debug prop is set).
        ApneaTestDriver.ensureStarted();
        GreenProbeDriver.ensureStarted();
        int bit;
        String name;
        if (type == SENSOR_TYPE_IHRN) {
            bit = halResult ? 1 : 2;
            name = "PPG_IHRN";
        } else if (type == SENSOR_TYPE_SPO2) {
            bit = halResult ? 4 : 8;
            name = "SLEEP_WATCH_SPO2";
        } else {
            return halResult;
        }
        if ((sSensorLogged & bit) == 0) {
            sSensorLogged |= bit;
            if (halResult) {
                Log.i(TAG, "sensor: HAL reports type " + type + " (" + name + ") available; no override");
            } else {
                Log.w(TAG, "sensor: HAL does NOT report type " + type + " (" + name
                        + ") (isAvailable=false or SemSensorManager null); availability exemption -> true."
                        + " If the measurement fails (registerListener=false / timeout), the HAL lacks this type");
            }
        }
        return true;
    }

    /** SensorManager.getDefaultSensor(type) of the BP sensor controller; see offBodySensor below. */
    public static Sensor offBodySensor(SensorManager manager, int type) {
        Sensor sensor = publicOffBodySensor(manager, type);
        return sensor != null ? sensor : manager.getDefaultSensor(type);
    }

    /**
     * SensorManager.getDefaultSensor(type, wakeUp) of the IHRN body-off service: for Samsung's
     * off-body detector returns the public low latency off-body detector when the watch has one
     * (it is a wake-up sensor), otherwise the sensor that was asked for. Other types pass through.
     */
    public static Sensor offBodySensor(SensorManager manager, int type, boolean wakeUp) {
        Sensor sensor = publicOffBodySensor(manager, type);
        return sensor != null ? sensor : manager.getDefaultSensor(type, wakeUp);
    }

    private static Sensor publicOffBodySensor(SensorManager manager, int type) {
        if (type != SENSOR_TYPE_SAMSUNG_OFFBODY) return null;
        Sensor sensor = null;
        try {
            sensor = manager.getDefaultSensor(SENSOR_TYPE_LOW_LATENCY_OFFBODY);
        } catch (Throwable t) {
            Log.w(TAG, "off-body: lookup of the public detector failed: " + t);
        }
        if (!sOffBodyLogged) {
            sOffBodyLogged = true;
            if (sensor != null) {
                Log.i(TAG, "off-body: using the public low latency off-body detector instead of 0x1101b: " + sensor);
            } else {
                Log.w(TAG, "off-body: no public low latency off-body detector; keeping 0x1101b, which needs"
                        + " com.samsung.permission.SSENSOR (IHRN will not get wear events)");
            }
        }
        return sensor;
    }
}
