package shminterop.shmbridge.common;

/**
 * Decisions for the watch's local fallback alarm ({@code AlarmMirror}), kept free of Android so
 * they can be tested on the JVM.
 *
 * <p>The watch arms one platform alarm but keeps two occurrences: the phone's next alarm
 * ({@code alarm/next}) and the snooze of a ring that happened only on the watch. A phone update
 * replaces only the phone's occurrence, so it never drops a watch-only snooze; the platform
 * alarm is armed for whichever live occurrence comes first.</p>
 *
 * <p>Each arming records its fire time, and the fire carries the time it was armed for. A fire
 * that was already dispatched when a newer occurrence replaced it no longer matches and is
 * dropped, so it cannot ring early or clear its successor.</p>
 */
public final class AlarmSlot {

    /** The local alarm fires this long after the occurrence, so the phone's ring can arrive first. */
    public static final long GRACE_MS = 5000;
    /**
     * A platform alarm is not delivered before its time. A fire that arrives this much earlier than
     * the time it carries was dispatched for an older arming while the newer one was being set.
     */
    public static final long EARLY_FIRE_MS = 1000;

    private AlarmSlot() {}

    /** Fire time of the occurrence {@code t}. */
    public static long fireAt(long t) {
        return t + GRACE_MS;
    }

    /** The occurrence {@code t} can still be armed: it is set and its fire time has not passed. */
    public static boolean live(long t, long now) {
        return t > 0 && fireAt(t) > now;
    }

    /**
     * The occurrence to arm: the earlier live one of the phone's alarm {@code t} and the watch-only
     * snooze {@code snooze}, or 0 when neither is live.
     */
    public static long next(long t, long snooze, long now) {
        boolean phone = live(t, now), watch = live(snooze, now);
        if (phone && watch) return Math.min(t, snooze);
        return phone ? t : watch ? snooze : 0;
    }

    /**
     * Whether a delivered fire belongs to the occurrence armed now.
     *
     * @param fired the fire time the fire carries; 0 for one armed by a version that did not record it
     * @param armed the fire time saved by the last arming; 0 when nothing is armed
     * @param now   the delivery time
     */
    public static boolean current(long fired, long armed, long now) {
        // Armed by an earlier version: there is nothing to compare, so it rings as it did then.
        if (fired == 0) return true;
        return fired == armed && now >= fired - EARLY_FIRE_MS;
    }
}
