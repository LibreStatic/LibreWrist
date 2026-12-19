package shminterop.shmbridge.watch;

import android.content.Context;

import androidx.health.services.client.HealthServices;
import androidx.health.services.client.HealthServicesClient;

/**
 * Entry point for workout recording through Health Services (androidx.health:health-services-client,
 * bundled into the bridge by patcher-app/app/own-code.gradle.kts): the client lookup used by
 * {@link WorkoutService}.
 */
final class WorkoutSupport {
    private WorkoutSupport() {}

    static HealthServicesClient client(Context context) {
        return HealthServices.getClient(context);
    }
}
