package shminterop.hc;

import android.content.Context;
import android.health.connect.HealthConnectException;
import android.health.connect.HealthConnectManager;
import android.health.connect.InsertRecordsResponse;
import android.health.connect.datatypes.BloodPressureRecord;
import android.health.connect.datatypes.BloodPressureRecord.BloodPressureMeasurementLocation;
import android.health.connect.datatypes.BloodPressureRecord.BodyPosition;
import android.health.connect.datatypes.Metadata;
import android.health.connect.datatypes.units.Pressure;
import android.os.Build;
import android.os.OutcomeReceiver;
import android.util.Log;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;

/** Writes through the platform's Health Connect, part of Android since 14 (API 34). */
final class HealthConnectWriter implements BpHealthConnectSync.Writer {
    @Override
    public void write(String clientRecordId, Instant time, ZoneOffset offset, int systolic, int diastolic) {
        if (Build.VERSION.SDK_INT < 34) return;
        Metadata metadata = new Metadata.Builder()
                .setClientRecordId(clientRecordId)
                .setRecordingMethod(Metadata.RECORDING_METHOD_ACTIVELY_RECORDED)
                .build();
        BloodPressureRecord record = new BloodPressureRecord.Builder(metadata, time,
                BloodPressureMeasurementLocation.BLOOD_PRESSURE_MEASUREMENT_LOCATION_UNKNOWN,
                Pressure.fromMillimetersOfMercury(systolic), Pressure.fromMillimetersOfMercury(diastolic),
                BodyPosition.BODY_POSITION_UNKNOWN)
                .setZoneOffset(offset)
                .build();
        application().getSystemService(HealthConnectManager.class).insertRecords(
                Collections.singletonList(record), Runnable::run,
                new OutcomeReceiver<InsertRecordsResponse, HealthConnectException>() {
                    @Override
                    public void onResult(InsertRecordsResponse response) {
                        Log.i(BpHealthConnectSync.TAG, "blood pressure written to Health Connect");
                    }

                    @Override
                    public void onError(HealthConnectException e) {
                        // The code tells a missing permission (ERROR_SECURITY) from other failures.
                        Log.w(BpHealthConnectSync.TAG, "Health Connect refused the blood pressure: code " + e.getErrorCode());
                    }
                });
    }

    private static Context application() {
        try {
            return (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
