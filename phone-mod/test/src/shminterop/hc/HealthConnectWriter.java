package shminterop.hc;

import java.time.Instant;
import java.time.ZoneOffset;

/** Host double: the real writer needs the Android platform. */
final class HealthConnectWriter implements BpHealthConnectSync.Writer {
    @Override
    public void write(String clientRecordId, Instant time, ZoneOffset offset, int systolic, int diastolic) {}
}
