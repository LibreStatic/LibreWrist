package shminterop.shmbridge.common;

/**
 * Decisions for the watch's local fallback alarm ({@code AlarmMirror}), kept free of Android so
 * they can be tested on the JVM.
 *
 * <p>The watch keeps two occurrences, each with its own platform alarm: the phone's next alarm
 * ({@code alarm/next}) and the snooze of a ring that happened only on the watch. A phone update
 * replaces only the phone's occurrence, so it never drops a watch-only snooze. Neither occurrence
 * waits for the other one to fire before it is armed, so no second platform call is needed once
 * the first one fires.</p>
 *
 * <p>An occurrence leaves only when its fire is consumed or the phone replaces it. Reaching its
 * fire time proves nothing: the fire may still be queued, or the process may have ended before it
 * consumed the fire. An overdue occurrence is therefore armed again (the platform delivers it at
 * once) rather than dropped. Only a re-arm after boot, an update or an exact-alarm permission
 * change drops an occurrence, and only one that is {@link #STALE_MS} overdue.</p>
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
    /**
     * A re-arm after boot, an update or an exact-alarm permission change drops an occurrence whose
     * fire time passed this long ago.
     */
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

    /** A re-arm drops the occurrence {@code t}: its fire is {@link #STALE_MS} overdue. */
    public static boolean stale(long t, long now) {
        return t > 0 && now - fireAt(t) >= STALE_MS;
    }

    /**
     * The phone's occurrence after {@code alarm/next}: an unchanged time keeps its occurrence, due
     * or not, since its fire may still be on its way; a new time is kept only while its fire time is
     * ahead; {@code next <= 0} clears it. The watch-only snooze is not touched.
     *
     * @param saved the saved phone occurrence, 0 if none
     * @param next  the time the phone sent, 0 for none
     */
    public static long phoneSlot(long saved, long next, long now) {
        if (next <= 0) return 0;
        if (next == saved) return saved;
        return live(next, now) ? next : 0;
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

    /**
     * Whether a copy made by {@link #maybeLegacySnooze} stays a watch-only snooze once the first
     * {@code alarm/next} after the upgrade arrives. The phone sends its current alarm on every
     * hello, so that update follows the upgrade's reconnection. If it names the copied time, the
     * copy was the phone's alarm and leaves, and a later cancel or move cannot leave it ringing. If
     * it names another time, the copy is taken as a watch snooze: the saved time alone cannot tell
     * that apart from a phone alarm that changed while the link was down for the upgrade.
     *
     * @param copy the copied time
     * @param next the time in the first phone update, 0 for none
     */
    public static boolean keepLegacyCopy(long copy, long next) {
        return copy > 0 && copy != next;
    }
}
