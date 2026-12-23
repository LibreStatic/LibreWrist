package shminterop.shmbridge.common;

/**
 * The watch's fallback alarm as a state machine, free of Android: {@code AlarmMirror} loads a
 * {@link State} from its preferences, applies one event here, commits the state, and then asks the
 * platform for the arming {@link #armAt} returns for each slot. The host simulation drives the same
 * code. Invariants: {@code docs/alarm-state-machine.md}.
 *
 * <p>Two occurrences, each with its own platform alarm: the phone's next alarm ({@link State#t},
 * owned by {@code alarm/next}) and the snooze of a ring that happened only on the watch
 * ({@link State#snooze}, owned by the watch). A fire carries the fire time it was armed for, which
 * names its occurrence ({@link AlarmSlot#current}).</p>
 */
public final class AlarmCore {

    /** The snooze of a watch-only ring. */
    public static final long SNOOZE_MS = 10 * 60 * 1000L;
    /** A phone ring that arrived up to this much before an occurrence counts as that occurrence's. */
    public static final long RING_MATCH_BEFORE_MS = 60_000L;

    /** The persisted state (one commit per event). */
    public static final class State {
        /** The phone's occurrence (epoch ms), 0 if none. */
        public long t;
        /** The watch-only snooze (epoch ms), 0 if none. */
        public long snooze;
        /** The state was written by watch bridge 1.19 or later, where the snooze has its own slot ({@link #MARK}). */
        public boolean slots;
        /** {@link #snooze} is a 1.18 time that may be the phone's alarm. */
        public boolean legacy;
        /** Last {@code alarm/ring} received (epoch ms). */
        public long ringAt;
        /** The watch-only ring that {@link #snooze} was taken on, by its name (0 if not known). */
        public long snoozedRing;

        public State copy() {
            State s = new State();
            s.t = t;
            s.snooze = snooze;
            s.slots = slots;
            s.legacy = legacy;
            s.ringAt = ringAt;
            s.snoozedRing = snoozedRing;
            return s;
        }

        @Override public String toString() {
            return "t=" + t + " snooze=" + snooze + (legacy ? " (legacy)" : "") + (slots ? "" : " (1.18)")
                    + " ringAt=" + ringAt;
        }
    }

    /**
     * Saved in the key where 1.18 keeps its armed fire. 1.18 never reads that key and writes or
     * removes it with every change, so the mark is there only if the last change was 1.19's or later.
     */
    public static final long MARK = -1;

    /** What to do with a delivered fire. */
    public enum Fire {
        /** Its occurrence is no longer saved: nothing changes. */
        DROPPED,
        /** Consumed; rings on the watch. */
        RING,
        /** Consumed; a ring is already sounding. */
        SUPPRESSED_RINGING,
        /** Consumed; the fork already rang the phone's ring for it. */
        SUPPRESSED_FORK,
        /** Consumed; the phone's ring already arrived. */
        SUPPRESSED_PHONE
    }

    /** A fire's outcome and the occurrence it named (0 when none can be told). */
    public static final class FireResult {
        public final Fire kind;
        public final long t;

        FireResult(Fire kind, long t) {
            this.kind = kind;
            this.t = t;
        }
    }

    private AlarmCore() {}

    /**
     * Upgrade from 1.18 or earlier, which kept a watch-only snooze in the phone's slot. A saved time
     * within one snooze of now may be such a snooze: it is copied to the snooze slot and marked, so
     * the first phone update can settle it ({@link AlarmSlot#keepLegacyCopy}). Until then, if it was
     * the phone's alarm, both fire together and are consumed once. Every event that changes the saved
     * occurrences runs this first. After a downgrade to 1.18 and back it runs again: a snooze left
     * from before the downgrade is dropped, since 1.18 could neither show nor clear it.
     *
     * @return the copied time, or 0
     */
    public static long migrate(State s, long now) {
        if (s.slots) return 0;
        s.slots = true;
        s.snooze = 0;
        s.legacy = false;
        if (AlarmSlot.maybeLegacySnooze(s.t, now, SNOOZE_MS)) {
            s.snooze = s.t;
            s.legacy = true;
            return s.t;
        }
        return 0;
    }

    /**
     * {@code alarm/next}: replaces the phone's occurrence ({@code next <= 0}: none). The watch-only
     * snooze is kept. An unchanged time keeps its occurrence, due or not. The first update after an
     * upgrade from 1.18 also settles a copied time.
     *
     * @return a short description for the log
     */
    public static String phoneUpdate(State s, long next, long now) {
        migrate(s, now);
        next = Math.max(next, 0);
        String settled = "";
        if (s.legacy) {
            if (AlarmSlot.keepLegacyCopy(s.snooze, next)) {
                settled = "; the time kept from an earlier version is a watch snooze";
            } else {
                s.snooze = 0;
                settled = "; the time kept from an earlier version was the phone's alarm";
            }
            s.legacy = false;
        }
        long saved = s.t;
        s.t = AlarmSlot.phoneSlot(saved, next, now);
        String what;
        if (next == saved) what = "t=" + (next == 0 ? "null" : String.valueOf(next)) + " unchanged";
        else if (next == 0) what = "no alarm";
        else if (s.t == 0) what = "t=" + next + " in the past: not scheduled";
        else what = "t=" + next + " (in " + ((next - now) / 1000) + " s)";
        return what + settled;
    }

    /**
     * Re-arm after boot, an update or an exact-alarm permission change: drops occurrences whose fire
     * is {@link AlarmSlot#STALE_MS} overdue.
     */
    public static void rearm(State s, long now) {
        migrate(s, now);
        if (AlarmSlot.stale(s.t, now)) s.t = 0;
        if (AlarmSlot.stale(s.snooze, now)) {
            s.snooze = 0;
            s.legacy = false;
        }
    }

    /**
     * A delivered fire. {@code fired} is the fire time the intent was armed for (0 when armed by an
     * earlier version, which armed the phone's slot). A fire whose occurrence is no longer saved is
     * dropped; otherwise the occurrence is consumed (both slots, if they hold the same time) before
     * anything rings.
     *
     * @param ringing      a ring is already sounding on the watch
     * @param forkPhoneRingAt when the fork last rang a phone ring (0 if never)
     */
    public static FireResult fire(State s, long fired, long now, boolean ringing, long forkPhoneRingAt) {
        migrate(s, now);
        if (!AlarmSlot.current(fired, s.t, s.snooze, now)) return new FireResult(Fire.DROPPED, 0);
        long t = fired > 0 ? fired - AlarmSlot.GRACE_MS : s.t;
        if (t > 0 && s.t == t) s.t = 0;
        if (t > 0 && s.snooze == t) {
            s.snooze = 0;
            s.legacy = false;
        }
        Fire kind;
        if (ringing) kind = Fire.SUPPRESSED_RINGING;
        // Only phone rings count as coverage: the watch's own rings belong to other occurrences.
        else if (t > 0 && forkPhoneRingAt > 0 && forkPhoneRingAt >= t - RING_MATCH_BEFORE_MS) kind = Fire.SUPPRESSED_FORK;
        else if (t > 0 && s.ringAt >= t - RING_MATCH_BEFORE_MS) kind = Fire.SUPPRESSED_PHONE;
        else kind = Fire.RING;
        return new FireResult(kind, t);
    }

    /**
     * The user snoozed the watch-only ring {@code ring}, named by the time it started in the fork or in
     * the bridge's own ringer. It replaces a pending watch snooze, never the phone's occurrence. The
     * watch keeps one snooze, the one of the newest ring: a Snooze that arrives late from an older
     * ring changes nothing while the newer one is pending. A name ahead of the clock was given before
     * the clock was set back and does not count.
     *
     * @return whether it was taken
     */
    public static boolean snooze(State s, long ring, long now) {
        migrate(s, now);
        if (s.snooze > 0 && ring < s.snoozedRing && s.snoozedRing <= now) return false;
        s.snooze = now + SNOOZE_MS - AlarmSlot.GRACE_MS;
        s.snoozedRing = ring;
        s.legacy = false;
        return true;
    }

    /** {@code alarm/ring} from the phone. */
    public static void phoneRing(State s, long now) {
        s.ringAt = now;
    }

    /** Alarm sync switched off: nothing is kept. */
    public static void clear(State s) {
        s.t = 0;
        s.snooze = 0;
        s.legacy = false;
        s.slots = true;
    }

    /** The fire time to arm for a slot holding {@code occurrence}, or 0 to cancel its platform alarm. */
    public static long armAt(long occurrence) {
        return occurrence > 0 ? AlarmSlot.fireAt(occurrence) : 0;
    }
}
