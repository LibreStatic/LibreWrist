package shminterop.shmbridge.alarm;

/**
 * Which of the bridge's starts the alert on screen belongs to, free of Android ({@link Link} sends
 * the intents to Samsung's app; the bridge's host simulation drives this class too). A stop names
 * the alert it ends and its last start, and is checked when it is carried out: a late or delayed stop never ends a
 * newer alert, and one that overtakes its start keeps that start from ringing. 0 names nothing (an
 * older bridge): such a stop ends whatever shows, as before.
 */
public final class ShownAlert {

    /** The alert of the last start: the user's action names it, also after a stop. */
    private long alert;
    /** The alert still showing: {@link #alert} until it is stopped or the user acts on it, then 0. */
    private long showing;
    /** The last start of the alert showing (a replay is a newer start of the same alert). */
    private long start;
    /** The last start a stop named. */
    private long stopped;

    public synchronized long alert() { return alert; }

    /** Whether {@code start} may still ring: not when its stop arrived first. */
    public synchronized boolean mayStart(long start) {
        return start == 0 || start != stopped;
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
        if (start != 0) stopped = start;
        if (start != 0 && showing != 0 && (alert != showing || start < this.start)) return false;
        showing = 0;
        return true;
    }

    /** The user acted on the alert. */
    public synchronized void acted() {
        showing = 0;
    }
}
