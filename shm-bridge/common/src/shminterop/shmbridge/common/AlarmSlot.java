package shminterop.shmbridge.common;

/**
 * Decisions for the watch's local fallback alarm ({@code AlarmMirror}), kept free of Android so
 * they can be tested on the JVM.
 *
 * <p>The watch arms one platform alarm but keeps two occurrences: the phone's next alarm
 * ({@code alarm/next}) and the snooze of a ring that happened only on the watch. A phone update
 * replaces only the phone's occurrence, so it never drops a watch-only snooze; the platform
 * alarm is armed for whichever occurrence comes first.</p>
 *
 * <p>An occurrence leaves only when its fire is consumed or the phone replaces it. Reaching its
 * fire time proves nothing: the fire may still be queued, or the platform alarm may have been
 * busy with the other occurrence. An overdue occurrence is therefore armed again (the platform
 * delivers it at once) rather than dropped. Only a re-arm after boot or an update drops an
 * occurrence, and only one that is {@link #STALE_MS} overdue.</p>
 *
 * <p>A fire carries the fire time it was armed for, which names its occurrence. A fire whose
 * occurrence is no longer saved (consumed, replaced or cleared) is dropped, so a fire that was
 * already dispatched cannot ring early, ring twice or clear its successor. Nothing else is taken
 * as proof: a saved arming would not show that the platform accepted it.</p>
 */
public final class AlarmSlot {

    /** The local alarm fires this long after the occurrence, so the phone's ring can arrive first. */
    public static final long GRACE_MS = 5000;
    /**
     * A platform alarm is not delivered before its time. A fire that arrives this much earlier than
     * the time it carries was dispatched for an older arming while the newer one was being set.
     */
    public static final long EARLY_FIRE_MS = 1000;
    /** A re-arm after boot or an update drops an occurrence whose fire time passed this long ago. */
    public static final long STALE_MS = 10 * 60 * 1000L;

    private AlarmSlot() {}

    /** Fire time of the occurrence {@code t}. */
    public static long fireAt(long t) {
        return t + GRACE_MS;
    }

    /** A new phone time {@code t} is worth keeping: it is set and its fire time has not passed. */
    public static boolean live(long t, long now) {
        return t > 0 && fireAt(t) > now;
    }

    /** A re-arm after boot or an update drops the occurrence {@code t}: its fire is {@link #STALE_MS} overdue. */
    public static boolean stale(long t, long now) {
        return t > 0 && now - fireAt(t) >= STALE_MS;
    }

    /**
     * The occurrence to arm: the earlier one of the phone's alarm {@code t} and the watch-only
     * snooze {@code snooze}, overdue or not, or 0 when neither is set.
     */
    public static long next(long t, long snooze) {
        if (t > 0 && snooze > 0) return Math.min(t, snooze);
        return t > 0 ? t : Math.max(snooze, 0);
    }

    /**
     * Whether a delivered fire belongs to an occurrence that is still saved.
     *
     * @param fired  the fire time the fire carries; 0 for one armed by a version that did not record it
     * @param t      the saved phone occurrence, 0 if none
     * @param snooze the saved watch-only snooze, 0 if none
     * @param now    the delivery time
     */
    public static boolean current(long fired, long t, long snooze, long now) {
        // Armed by an earlier version: there is nothing to compare, so it rings as it did then.
        if (fired == 0) return true;
        long at = fired - GRACE_MS;
        return at > 0 && (at == t || at == snooze) && now >= fired - EARLY_FIRE_MS;
    }

    /**
     * Upgrade from a version that kept a watch-only snooze in the phone's slot: whether the saved
     * phone time {@code t} may be such a snooze and must also be kept as one. A snooze is never
     * more than {@code snoozeMs} ahead of the moment it was set.
     */
    public static boolean maybeLegacySnooze(long t, long now, long snoozeMs) {
        return live(t, now) && t <= now + snoozeMs;
    }
}
