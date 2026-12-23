package shminterop.shmbridge.common;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Short history of the Clock app's alarm trigger times, used to tell the ringing alarm from an
 * "upcoming alarm" reminder (some Clock apps post one 1 h and 15 min before, same category and
 * flags as the ring).
 *
 * <p>A ring is only believed when the notification's post time falls inside
 * {@code [t - BEFORE_MS, t + AFTER_MS]} of a known trigger {@code t}, and only called a reminder
 * when a later trigger was already known when it was posted. The history (not just the current next alarm) matters: when the
 * real alarm fires the Clock app usually advances its next alarm to the following occurrence,
 * possibly before the ringing notification is posted. Pure Java, no Android: compiled into both
 * bridges and into the host tests.</p>
 */
public final class AlarmWindow {

    /** A ring this much before a trigger time still counts as that alarm's. */
    public static final long BEFORE_MS = 2 * 60 * 1000L;
    /**
     * A ring this long after a trigger time still counts (late or re-posted notification). Kept
     * short on purpose: with two alarms close together, the reminder of the second one must not
     * match the first one. A snooze needs no wide window: the Clock app registers the snoozed
     * instance as its next alarm clock, so the snooze time is recorded like any trigger.
     */
    public static final long AFTER_MS = 10 * 60 * 1000L;
    /** A trigger time stays in the history until {@code now > t + KEEP_MS}. */
    public static final long KEEP_MS = 24 * 60 * 60 * 1000L;
    public static final int MAX_ENTRIES = 16;

    /** Longest pre-alert lead a Clock app is known to use (Xiaomi: 1 h), plus margin. */
    public static final long PRE_ALERT_MAX_MS = 65 * 60 * 1000L;

    /**
     * Xiaomi schedules silent bedtime events as alarm clocks, potentially hours before
     * the actual ring. Only an explicit zero means no ring; negative means unavailable.
     * Never move a trigger backwards on a stale setting.
     */
    public static long realTrigger(long reported, long vendor) {
        return vendor == 0 || vendor > reported ? vendor : reported;
    }

    /** Android's time and Xiaomi's setting may round the same alarm differently. */
    static final long ROUNDING_MS = 1000L;

    /**
     * The Clock app's next ring while Android's next alarm clock names no Clock app: another app's
     * alarm clock comes first, or it carries no show intent. Android then says nothing about the
     * Clock app, but Xiaomi's setting still does: a time, or zero for no ring.
     *
     * <p>-1 when the setting does not help: missing (not Xiaomi), already past, or before
     * {@code reported}. Android names the earliest alarm clock of all apps, so an alarm still set
     * for an earlier time would be the one reported.</p>
     */
    public static long behindAnother(long reported, long vendor, long now) {
        if (vendor == 0) return 0;
        return vendor > now && vendor >= reported - ROUNDING_MS ? vendor : -1;
    }

    /** A distant wake-up time can drive offline scheduling, but cannot disprove a live ring. */
    public static long notificationTrigger(long reported, long resolved) {
        return resolved - reported > PRE_ALERT_MAX_MS ? reported : resolved;
    }

    /** Independent Android and Xiaomi updates can briefly expose different schedules. */
    public static final class ScheduleCheck {
        public static final long SETTLE_MS = 1500L;
        private long reported, resolved, since, published = -1;
        private boolean followUpPending;

        /**
         * Whether to send {@code ringTime} to the watch. A timer re-read sends only a time the watch
         * has not received: the watch keeps a local snooze in the same alarm slot, and resending an
         * unchanged time would replace it. Callback and hello requests always send.
         */
        public boolean shouldSend(long ringTime, boolean timer) {
            return !timer || ringTime != published;
        }

        /** Call only after the send was accepted, so a refused send is retried. */
        public void sent(long ringTime) {
            published = ringTime;
        }

        /** One extra read per wide-gap pair in case the vendor write arrives without a callback. */
        public boolean takeFollowUp() {
            boolean pending = followUpPending;
            followUpPending = false;
            return pending;
        }

        /** Require the same wide-gap pair on a later read, not just duplicate broadcasts. */
        public boolean ready(long androidTime, long ringTime, long elapsed) {
            if (androidTime != reported || ringTime != resolved) {
                reported = androidTime;
                resolved = ringTime;
                since = elapsed;
                followUpPending = ringTime - androidTime > PRE_ALERT_MAX_MS;
            }
            return ringTime - androidTime <= PRE_ALERT_MAX_MS || elapsed - since >= SETTLE_MS;
        }
    }

    public enum Verdict {
        /** Inside the window of a known alarm: a real ring. */
        MATCH,
        /** A known alarm is still in the future and none is near: a pre-alarm reminder. */
        EARLY,
        /** No usable knowledge: callers keep the old behaviour (ring). */
        UNKNOWN
    }

    /** Trigger time -> when it was first recorded (0 = unknown, from the old format). */
    private final Map<Long, Long> times = new LinkedHashMap<>();

    /**
     * Records {@code t} as the Clock app's current next alarm (ignored if {@code t <= 0}) and
     * prunes. Callers pass a snapshot of the next alarm, so any other trigger still more than
     * {@link #BEFORE_MS} ahead was moved or cancelled: it is dropped, or the reminder of the new
     * alarm could match it. Triggers already reached (or about to be) stay, for late or
     * re-posted notifications and snoozes.
     */
    public synchronized void record(long t, long now) {
        if (t > 0) times.keySet().removeIf(x -> x != t && x > now + BEFORE_MS);
        if (t > 0 && !times.containsKey(t)) {
            times.put(t, now);
            while (times.size() > MAX_ENTRIES) {
                // drop the oldest (smallest) trigger time
                long min = Long.MAX_VALUE;
                for (long x : times.keySet()) if (x < min) min = x;
                times.remove(min);
            }
        }
        prune(now);
    }

    /** {@link #decide(long, long)} for a notification posted just now. */
    public synchronized Verdict decide(long now) {
        return decide(now, now);
    }

    /**
     * Verdict for a Clock alarm notification posted at {@code postedAt}, checked at {@code now}
     * (later when an active notification is replayed). MATCH if a known trigger is near the post
     * time. EARLY only if a trigger at most {@link #PRE_ALERT_MAX_MS} later (as far ahead as a
     * pre-alert can be) was already known before it was posted: a trigger
     * learned at or after the post (the bridge never saw this occurrence and the Clock app had
     * already moved on to the next one) says nothing about it, so that case stays UNKNOWN and the
     * notification rings as before.
     */
    public synchronized Verdict decide(long postedAt, long now) {
        prune(now);
        boolean future = false;
        for (Map.Entry<Long, Long> e : times.entrySet()) {
            long t = e.getKey();
            if (t - BEFORE_MS <= postedAt && postedAt <= t + AFTER_MS) return Verdict.MATCH;
            if (t > postedAt + BEFORE_MS && t - postedAt <= PRE_ALERT_MAX_MS
                    && e.getValue() < postedAt) future = true;
        }
        return future ? Verdict.EARLY : Verdict.UNKNOWN;
    }

    /**
     * The Clock app has no next alarm: the triggers still more than {@link #BEFORE_MS} ahead were
     * cancelled and are dropped. Reached triggers stay, for late notifications and snoozes.
     */
    public synchronized void forgetFuture(long now) {
        times.keySet().removeIf(x -> x > now + BEFORE_MS);
        prune(now);
    }

    /** The nearest known trigger time after {@code now}, or 0 if none (for log messages). */
    public synchronized long nearestFuture(long now) {
        long best = 0;
        for (long t : times.keySet()) if (t > now && (best == 0 || t < best)) best = t;
        return best;
    }

    public synchronized void clear() {
        times.clear();
    }

    public synchronized int size() {
        return times.size();
    }

    /** Comma-separated {@code trigger:recordedAt} pairs, for SharedPreferences. */
    public synchronized String serialize() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Long, Long> e : times.entrySet()) {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
        return sb.toString();
    }

    /**
     * Inverse of {@link #serialize}; null, empty or garbage entries are skipped. A bare trigger
     * (the first format, without {@code :recordedAt}) counts as recorded at 0.
     */
    public static AlarmWindow parse(String s) {
        AlarmWindow w = new AlarmWindow();
        if (s == null) return w;
        for (String part : s.split(",")) {
            try {
                String[] tl = part.trim().split(":", -1);
                if (tl.length > 2) continue;
                long t = Long.parseLong(tl[0]);
                long learned = tl.length == 2 ? Long.parseLong(tl[1]) : 0;
                if (t > 0 && learned >= 0 && !w.times.containsKey(t) && w.times.size() < MAX_ENTRIES) {
                    w.times.put(t, learned);
                }
            } catch (NumberFormatException ignored) {
                // skip garbage
            }
        }
        return w;
    }

    private void prune(long now) {
        times.keySet().removeIf(t -> now > t + KEEP_MS);
    }
}
