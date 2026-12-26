package shminterop.hc;

import android.util.Log;

import com.samsung.android.shealthmonitor.bp.roomdata.data.BloodPressureData;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Copies each blood pressure reading the patched SHM phone app saves into Health Connect.
 *
 * Called from the hook in the BP DAO's insert method. The write runs on a daemon worker: the
 * insert never waits on it and no failure reaches it. Readings are health data: never log them.
 */
public final class BpHealthConnectSync {
    static final String TAG = "BpHealthConnect";

    interface Writer {
        void write(String clientRecordId, Instant time, ZoneOffset offset, int systolic, int diastolic);
    }

    static volatile Writer writer = new HealthConnectWriter();
    static volatile Clock clock = Clock.systemUTC();

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, TAG);
        t.setDaemon(true);
        return t;
    });

    private BpHealthConnectSync() {}

    /** Hook target, invoked before Room inserts a BloodPressureData row. */
    public static void onBloodPressureSaved(BloodPressureData data) {
        try {
            // Read the values now: SHM may change the object after the insert.
            long timeMs = data.getStartTime();
            Instant time = recordTime(timeMs, clock.instant());
            ZoneOffset offset = zoneOffset(data.getTimeOffset(), time);
            int systolic = data.getSystolic();
            int diastolic = data.getDiastole();
            WORKER.execute(() -> {
                try {
                    // A fixed id per measurement: saving it again updates the same record.
                    writer.write("shm-bp-" + timeMs, time, offset, systolic, diastolic);
                } catch (Throwable t) {
                    logFailure(t);
                }
            });
        } catch (Throwable t) {
            logFailure(t);
        }
    }

    /** Health Connect rejects timestamps in the future (e.g. a watch clock slightly ahead). */
    static Instant recordTime(long timeMs, Instant now) {
        Instant time = Instant.ofEpochMilli(timeMs);
        return time.isAfter(now) ? now : time;
    }

    /** SHM stores the offset in ms (0 is UTC); the phone's zone replaces an impossible one. */
    static ZoneOffset zoneOffset(long offsetMs, Instant time) {
        long seconds = offsetMs / 1000L;
        return Math.abs(seconds) <= ZoneOffset.MAX.getTotalSeconds()
                ? ZoneOffset.ofTotalSeconds((int) seconds)
                : ZoneId.systemDefault().getRules().getOffset(time);
    }

    /** Only the class name: exception messages can quote the values. */
    static void logFailure(Throwable t) {
        Log.w(TAG, "blood pressure not written to Health Connect: " + t.getClass().getName());
    }
}
