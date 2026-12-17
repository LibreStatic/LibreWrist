package com.samsung.android.sdk.healthdata;

import android.content.Context;

/** Compile-only signature stub; the real class ships inside Samsung Health. */
public class HealthDataStore {
    public interface ConnectionListener {
        void onConnected();

        void onConnectionFailed(HealthConnectionErrorResult result);

        void onDisconnected();
    }

    public HealthDataStore(Context context, ConnectionListener listener) { throw new RuntimeException("stub"); }

    public void connectService() { throw new RuntimeException("stub"); }

    public void disconnectService() { throw new RuntimeException("stub"); }
}
