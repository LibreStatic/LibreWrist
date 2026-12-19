package shminterop.shmbridge.watch;

import android.content.Context;

import androidx.health.services.client.HealthServices;
import androidx.health.services.client.HealthServicesClient;

/**
 * Entry point for workout recording through Health Services (androidx.health:health-services-client,
 * bundled into the bridge by patcher-app/app/own-code.gradle.kts). Only the client lookup exists so far;
 * nothing calls it yet.
 */
final class WorkoutSupport {
    private WorkoutSupport() {}

    static HealthServicesClient client(Context context) {
        return HealthServices.getClient(context);
    }
}
