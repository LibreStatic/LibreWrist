package shminterop.shmbridge.watch;

/**
 * Pure Java decision logic for the collector's two modes (docs/shealth-local-sync.md):
 * ACTIVE becomes REST after {@link #REST_AFTER_MIN} consecutive minutes with no steps while on the
 * wrist (unknown wear counts as on the wrist); REST becomes ACTIVE on a minute with at least
 * {@link #WAKE_STEPS} steps or when the watch is taken off. Minutes without an epoch count as
 * zero-step minutes, so callers report sealed epochs through {@link #observe} and the sealed
 * boundary through {@link #advance}. Not thread-safe: use from one thread.
 */
public final class RestModeTracker {

    public enum Mode { ACTIVE, REST }

    public static final int REST_AFTER_MIN = 20;
    public static final int WAKE_STEPS = 20;

    private Mode mode = Mode.ACTIVE;
    private boolean offWrist;
    /** First minute of the current no-steps run; -1 until known. */
    private long zeroSince = -1;

    public Mode mode() { return mode; }

    /** Feeds one sealed epoch (in minute order). Returns the mode afterwards. */
    public Mode observe(long minute, int steps, int wear) {
        if (wear == 0) {
            onWear(minute, false);
        } else if (wear == 1 && offWrist) {
            onWear(minute, true);
        }
        if (steps > 0) {
            zeroSince = minute + 1;
            if (mode == Mode.REST && steps >= WAKE_STEPS) mode = Mode.ACTIVE;
        }
        return mode;
    }

    /** Wear change seen directly (before the epoch is sealed). Taking the watch off leaves REST at once. */
    public Mode onWear(long minute, boolean onWrist) {
        if (!onWrist) {
            offWrist = true;
            zeroSince = minute + 1;
            mode = Mode.ACTIVE;
        } else if (offWrist) {
            offWrist = false;
            zeroSince = minute;
        }
        return mode;
    }

    /** All minutes below {@code sealedUpTo} are known. May switch ACTIVE to REST. */
    public Mode advance(long sealedUpTo) {
        if (zeroSince < 0) zeroSince = sealedUpTo;
        if (mode == Mode.ACTIVE && !offWrist && sealedUpTo - zeroSince >= REST_AFTER_MIN) {
            mode = Mode.REST;
        }
        return mode;
    }
}
