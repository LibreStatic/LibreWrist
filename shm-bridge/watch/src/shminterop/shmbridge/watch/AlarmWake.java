package shminterop.shmbridge.watch;

import android.content.Context;
import android.os.PowerManager;
import android.util.Log;

/**
 * Keeps the watch CPU awake while an alarm message is acted on.
 *
 * <p>A frame from the phone wakes the CPU only for a moment, and a broadcast only until
 * {@code onReceive} returns. The steps after that run from {@link android.os.Handler} timers
 * ({@link SamsungAlarm#onForkRing} waits before the fork rings), and those count uptime: they stop
 * while the CPU is suspended. The watch's own alarm does not cover a ring that stalls there, because
 * the phone's ring has already been recorded.</p>
 */
final class AlarmWake {

    /**
     * Longer than the steps of one message: the wait for Samsung's copy, its dismiss, the start of
     * the fork and the late looks for a copy. The lock always ends by itself.
     */
    private static final long HOLD_MS = 30_000;

    private static PowerManager.WakeLock lock;

    private AlarmWake() {}

    /** Holds the CPU for {@link #HOLD_MS} from now; a further call starts the time again. */
    static synchronized void hold(Context c) {
        try {
            if (lock == null) {
                PowerManager pm = c.getApplicationContext().getSystemService(PowerManager.class);
                lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shmbridge:alarm-steps");
                lock.setReferenceCounted(false);
            }
            lock.acquire(HOLD_MS);
        } catch (RuntimeException e) {
            Log.w(BridgeHub.TAG, "alarm steps wake lock: " + e);
        }
    }
}
