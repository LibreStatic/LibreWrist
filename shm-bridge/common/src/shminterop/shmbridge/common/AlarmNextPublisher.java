package shminterop.shmbridge.common;

/**
 * The phone's {@code alarm/next} decisions, free of Android: {@code CommsHub} reads Android's next
 * alarm clock (and Xiaomi's setting), asks {@link #read} what to do, runs the timers it names and
 * sends. The host simulation drives the same code. Invariants: {@code docs/alarm-state-machine.md}.
 *
 * <p>A request is an Android callback or a hello; a timer read is the settling retry or the
 * one-off 10-second follow-up. A request teaches the ring history until a settled read handles it,
 * and stays to be sent until the link queue accepts a send, so neither a read deferred while a new
 * Xiaomi pair settles nor a refused send loses it. Without a request to send, a timer read sends
 * only a time the queue has not accepted yet.</p>
 */
public final class AlarmNextPublisher {

    /** Delay of the one-off follow-up read after a wide (Xiaomi) pair settles. */
    public static final long FOLLOW_UP_MS = 10_000L;

    /** What one read asks for. The caller cancels the retry timer first, always. */
    public static final class Step {
        /** Record the time in the ring history (only a request may teach it). */
        public boolean learn;
        /** Cancel the follow-up timer. */
        public boolean cancelFollowUp;
        /** Post the settling retry after this many ms (-1: none). */
        public long retryIn = -1;
        /** Post the follow-up after this many ms (-1: none). */
        public long followUpIn = -1;
        /** Send {@link #t} ({@code 0}: null). */
        public boolean send;
        public long t;
    }

    private final AlarmWindow.ScheduleCheck check = new AlarmWindow.ScheduleCheck();
    /** A request no settled read has handled yet: it may teach the history. */
    private boolean learnPending;
    /** A request whose send the queue has not accepted yet: the watch may not hold even an unchanged time. */
    private boolean sendPending;

    /** A callback or hello asked for the time. */
    public void requested() {
        learnPending = true;
        sendPending = true;
    }

    /**
     * One read of the next alarm clock.
     *
     * @param timer    a timer read, not a callback or hello
     * @param reported Android's next alarm clock, the Clock app's or one that hides it (0: none)
     * @param t        the time to mirror (Xiaomi's real ring, else {@code reported}; 0: none)
     * @param elapsed  monotonic clock (ms)
     */
    public Step read(boolean timer, long reported, long t, long elapsed) {
        if (!timer) requested();
        Step s = new Step();
        s.learn = learnPending;
        s.t = t;
        if (t - reported <= AlarmWindow.PRE_ALERT_MAX_MS) s.cancelFollowUp = true;
        if (!check.ready(reported, t, elapsed)) {
            // A new pair settles on its own: an older follow-up must not run before the retry.
            s.cancelFollowUp = true;
            s.retryIn = AlarmWindow.ScheduleCheck.SETTLE_MS;
            return s;
        }
        if (check.takeFollowUp()) {
            s.cancelFollowUp = true;
            s.followUpIn = FOLLOW_UP_MS;
        }
        learnPending = false;
        s.send = check.shouldSend(t, !sendPending);
        return s;
    }

    /** The link queue accepted the send of {@code t}; a refused send is not recorded, so a later read retries it. */
    public void accepted(long t) {
        sendPending = false;
        check.sent(t);
    }
}
