package com.samsung.android.shealthmonitor.bp.roomdata.data;

/** Mutable host test double for BloodPressureData. */
public class BloodPressureData {
    private final long startTime;
    private final long timeOffset;
    private final int systolic;
    private final int diastole;
    private final int heartRate;

    public BloodPressureData(long startTime, long timeOffset, int systolic, int diastole, int heartRate) {
        this.startTime = startTime;
        this.timeOffset = timeOffset;
        this.systolic = systolic;
        this.diastole = diastole;
        this.heartRate = heartRate;
    }

    public long getStartTime() { return startTime; }
    public long getTimeOffset() { return timeOffset; }
    public int getSystolic() { return systolic; }
    public int getDiastole() { return diastole; }
    public int getHeartRate() { return heartRate; }
}
