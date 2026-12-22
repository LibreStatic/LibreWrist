package shminterop.shmbridge.alarm;

import java.util.HashMap;
import java.util.Map;

/**
 * Which of the bridge's starts the alert on screen belongs to, free of Android ({@link Link} sends
 * the intents to Samsung's app; the bridge's host simulation drives this class too). A stop names
 * the alert it ends and its last start, and is checked when it is carried out: a late or delayed stop
 * never ends a newer alert, and one that overtakes starts of its alert keeps them from ringing. 0
 * names nothing (an older bridge): such a stop ends whatever shows, as before.
 */
public final class ShownAlert {

    /** The alert of the last start: the user's action names it, also after a stop. */
    private long alert;
    /** The alert still showing: {@link #alert} until it is stopped or the user acts on it, then 0. */
    private long showing;
    /** The last start of the last alert shown (a replay is a newer start of the same alert). */
    private long start;
    /** How long a start can still arrive after the stop that ended it. Starts are named by their time. */
    private static final long KEEP_MS = 60_000L;
    /** The last start that a stop ended, by alert: any start up to it that arrives later is over too. */
    private final Map<Long, Long> stopped = new HashMap<>();

    public synchronized long alert() { return alert; }

    /**
     * Whether {@code start} of {@code alert} may still ring: not when a stop that ends it arrived
     * first, nor when a newer start did (Android may launch the newer of two pending ones first).
     */
    public synchronized boolean mayStart(long alert, long start) {
        if (start == 0) return true;
        boolean overtaken = start < this.start && this.start - start < KEEP_MS;
        return !overtaken && start > stopped.getOrDefault(alert, 0L);
    }

    /**
     * A start of {@code alert} was dropped by {@link #mayStart}. Returns whether the bridge
     * has to know: when another alert still shows, which the bridge took for replaced.
     */
    public synchronized boolean skipped(long alert) {
        return showing != 0 && alert != showing;
    }

    /** {@code start} went through and shows {@code alert}. */
    public synchronized void started(long alert, long start) {
        this.alert = alert;
        this.showing = alert;
        this.start = start;
    }

    /**
     * {@code start} did not go through. Returns whether the bridge has to know: not when it was a
     * replay of the alert showing, which stays and is now this start's.
     */
    public synchronized boolean failed(long alert, long start) {
        if (alert != 0 && alert == showing) {
            this.start = start;
            return false;
        }
        return start != 0;
    }

    /**
     * Whether a stop of {@code alert}, up to its start {@code start}, ends what shows now; asked when
     * the stop is carried out. It ends that alert also when its last start, a replay, has not arrived
     * yet, but not when the bridge started it again after the stop (a pause).
     */
    public synchronized boolean stop(long alert, long start) {
        if (start != 0) {
            stopped.values().removeIf(s -> start - s > KEEP_MS);
            stopped.merge(alert, start, Math::max);
        }
        if (start != 0 && showing != 0 && (alert != showing || start < this.start)) return false;
        showing = 0;
        return true;
    }

    /** The user acted on the alert. */
    public synchronized void acted() {
        showing = 0;
    }
}
