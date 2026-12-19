package shminterop.shmbridge.watch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Shell entry point of the workout recorder (docs/workouts.md). In the manifest it is exported but
 * protected with {@code android.permission.DUMP}, the guard of {@link BridgeActionReceiver}: only the
 * system, the app itself and the shell (adb) can send it broadcasts. It only forwards to
 * {@link WorkoutService}, which is not exported.
 *
 * <pre>
 * adb shell am broadcast -n shminterop.shmbridge.watch/.WorkoutActionReceiver \
 *     -a shminterop.shmbridge.watch.action.WORKOUT_START --es sport running
 * adb shell am broadcast -n shminterop.shmbridge.watch/.WorkoutActionReceiver \
 *     -a shminterop.shmbridge.watch.action.WORKOUT_STOP
 * </pre>
 */
public class WorkoutActionReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context c, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (WorkoutService.ACTION_START.equals(action)) {
            String sport = intent.getStringExtra(WorkoutService.EXTRA_SPORT);
            if (WorkoutService.typeOf(sport) == null) {
                Log.w(BridgeHub.TAG, "workout: START needs --es sport running|walking|cycling");
                return;
            }
            WorkoutService.start(c, sport);
        } else if (WorkoutService.ACTION_STOP.equals(action)) {
            WorkoutService.stop(c);
        }
    }
}
