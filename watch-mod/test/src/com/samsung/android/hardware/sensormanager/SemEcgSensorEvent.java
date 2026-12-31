package com.samsung.android.hardware.sensormanager;

import android.os.Bundle;

/**
 * Host-test double of the vendor ECG event (run-tests.sh only, never dexed). Behavioural: it keeps
 * the bundle, and getRawValueList reads the "value" key, the one EcgAdapter writes.
 */
public class SemEcgSensorEvent extends SemSensorEvent {
    private final Bundle bundle;

    public SemEcgSensorEvent(int sensorId, Bundle bundle) {
        this.bundle = bundle;
    }

    public int[] getRawValueList() {
        return bundle.getIntArray("value");
    }
}
