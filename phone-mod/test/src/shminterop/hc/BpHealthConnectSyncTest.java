package shminterop.hc;

import android.util.Log;

import com.samsung.android.shealthmonitor.bp.roomdata.data.BloodPressureData;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.TimeZone;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Plain main-based tests of BpHealthConnectSync (run-tests.sh only). Exits non-zero on failure. */
public final class BpHealthConnectSyncTest {
    private static final long TIME = 1700000000000L;
    private static int failures;

    public static void main(String[] args) throws Exception {
        BlockingQueue<String> written = new LinkedBlockingQueue<>();
        BpHealthConnectSync.Writer recorder = (id, time, offset, sys, dia) ->
                written.add(id + " " + time.toEpochMilli() + " " + offset + " " + sys + "/" + dia);

        Instant now = Instant.ofEpochMilli(TIME);
        BpHealthConnectSync.clock = Clock.fixed(now, ZoneOffset.UTC);
        BpHealthConnectSync.writer = recorder;
        BpHealthConnectSync.onBloodPressureSaved(new BloodPressureData(TIME, 3600000L, 120, 80, 70));
        check(("shm-bp-" + TIME + " " + TIME + " +01:00 120/80").equals(written.poll(3, TimeUnit.SECONDS)), "reading written");

        long ahead = TIME + 209L;
        BpHealthConnectSync.onBloodPressureSaved(new BloodPressureData(ahead, 3600000L, 120, 80, 70));
        check(("shm-bp-" + ahead + " " + TIME + " +01:00 120/80").equals(written.poll(3, TimeUnit.SECONDS)),
                "future timestamp clamped while keeping clientRecordId");

        BpHealthConnectSync.onBloodPressureSaved(null);
        BpHealthConnectSync.onBloodPressureSaved(new BloodPressureData(TIME, 0L, 123, 80, 70) {
            @Override
            public int getSystolic() { throw new IllegalStateException("123"); }
        });
        BpHealthConnectSync.writer = (id, time, offset, sys, dia) -> { throw new IllegalArgumentException("bad " + sys); };
        BpHealthConnectSync.onBloodPressureSaved(new BloodPressureData(TIME, 0L, 123, 80, 70));
        for (int i = 0; i < 300 && Log.LINES.size() < 3; i++) Thread.sleep(10);
        check(Log.LINES.size() == 3, "each failure is logged and none reaches the insert");
        check(Log.LINES.stream().noneMatch(l -> l.contains("123")), "no reading in the log");

        BpHealthConnectSync.writer = recorder;
        BpHealthConnectSync.onBloodPressureSaved(new BloodPressureData(TIME, 0L, 121, 81, 70));
        check(written.poll(3, TimeUnit.SECONDS) != null, "the worker survives a failed write");

        // Not UTC, or the zero check would also pass with the phone's zone.
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        Instant t = Instant.ofEpochMilli(TIME);
        ZoneOffset local = ZoneId.systemDefault().getRules().getOffset(t);
        check(BpHealthConnectSync.zoneOffset(-10800000L, t).equals(ZoneOffset.ofHours(-3)), "negative offset");
        check(BpHealthConnectSync.zoneOffset(0L, t).equals(ZoneOffset.UTC), "zero is UTC");
        check(BpHealthConnectSync.zoneOffset(Long.MAX_VALUE, t).equals(local), "impossible offset uses the phone's zone");

        check(BpHealthConnectSync.recordTime(TIME - 1000L, now).equals(Instant.ofEpochMilli(TIME - 1000L)), "past timestamp unchanged");
        check(BpHealthConnectSync.recordTime(TIME, now).equals(now), "equal timestamp unchanged");
        check(BpHealthConnectSync.recordTime(TIME + 209L, now).equals(now), "future timestamp clamped to now");

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + what);
        }
    }
}
