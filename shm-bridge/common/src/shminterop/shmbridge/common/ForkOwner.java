package shminterop.shmbridge.common;

/**
 * Who owns the alert of the Samsung Alarm fork, free of Android ({@code AlarmFork} sends the
 * intents). The fork shows one alert at a time, so every stop and every user action is decided by
 * its current owner: nobody, the watch's own fallback ring, or one phone alarm (by id). Keeping the
 * owner as one value leaves no state where the alert is both local and a phone alarm's.
 * Invariants: {@code docs/alarm-state-machine.md}.
 */
public final class ForkOwner {

    /** The fork applies a stop up to 2 s after its last start: a newer start in that time could be stopped too. */
    public static final long STOP_SETTLE_MS = 2500;

    public enum Kind { NONE, LOCAL, PHONE }

    /** A phone {@code alarm/stop} outcome. */
    public enum Stop {
        /** Sent to the fork. */
        SENT,
        /** Not sent: the fork rings the watch's own alarm. */
        KEPT_LOCAL,
        /** Not sent: the fork rings another phone alarm. */
        OTHER_ID
    }

    /** Where a user action on the fork's alert goes. */
    public enum Route {
        /** To the phone, for {@link Action#id}. */
        PHONE,
        /** The watch's own ring: Snooze snoozes it on the watch, Dismiss ends it. */
        LOCAL,
        /** Nothing rings: ignored. */
        NONE
    }

    /** A routed user action: {@link #id} is the phone alarm's for {@link Route#PHONE}, else null. */
    public static final class Action {
        public final Route route;
        public final String id;

        Action(Route route, String id) {
            this.route = route;
            this.id = id;
        }
    }

    /** One alert sent to the fork: its owner, its name and whether the phone has stopped its ring. */
    private static final class Alert {
        static final Alert NONE = new Alert(Kind.NONE, null, 0, false);
        final Kind kind;
        final String phoneId;
        /** Echoed by the fork in the user's action. 0 is never a name (an older fork names none). */
        final long name;
        /** A phone {@code alarm/stop} for its id arrived: the ring the user saw is over on the phone. */
        final boolean stopped;

        Alert(Kind kind, String phoneId, long name, boolean stopped) {
            this.kind = kind;
            this.phoneId = phoneId;
            this.name = name;
            this.stopped = stopped;
        }

        boolean isPhone(String id) { return kind == Kind.PHONE && id.equals(phoneId); }
        Alert stop() { return kind == Kind.PHONE ? new Alert(kind, phoneId, name, true) : this; }
    }

    /**
     * The alert of the last ring, and the one it replaced: the user's action can reach the bridge
     * after the next ring took the fork, so it names its alert.
     */
    private Alert cur = Alert.NONE, prev = Alert.NONE;
    /** What {@link #ringing}, {@link #ringAt} and {@link #phoneRingAt} were for {@link #prev}, for {@link #startFailed}. */
    private boolean prevRinging;
    private long prevRingAt, prevPhoneRingAt;
    /** The last name given: names only grow, even after the current alert was dismissed. */
    private long lastName;
    /** The alert is sounding: set on ring, cleared on stop and on the user's action. */
    private boolean ringing;
    private long ringAt, phoneRingAt, stoppedAt, stopSentAt;

    public synchronized Kind kind() { return cur.kind; }
    public synchronized String phoneId() { return cur.phoneId; }
    public synchronized boolean ringing() { return ringing; }

    /** The current alert's name (0: none). */
    public synchronized long alert() { return cur.name; }

    /** When the last ring was sent to the fork. */
    public synchronized long ringAt() { return ringAt; }

    /** When the last phone ring (one with an id) was sent to the fork: the fallback's coverage reads only this. */
    public synchronized long phoneRingAt() { return phoneRingAt; }

    /** The last phone {@code alarm/stop}, sent or not: a ring the bridge delays is not started after it. */
    public synchronized long stoppedAt() { return stoppedAt; }

    /**
     * Whether the watch's own ring may use the fork. Not while it shows a phone alert, whose stop and
     * actions would then apply to the watch's ring; not right after a stop, which the fork may still
     * apply to a newer start.
     */
    public synchronized boolean freeForLocal(long now) {
        if (ringing && cur.kind == Kind.PHONE) return false;
        return now - stopSentAt >= STOP_SETTLE_MS;
    }

    /**
     * The name a ring for {@code id} (null: the watch's own ring) would get. A replay of a phone
     * ring the phone has not stopped keeps the name, so an action taken on the earlier start still
     * names the current alert. Each of the watch's own rings is another occurrence and gets its own
     * name; sending the same one again after a pause reuses {@link #alert}.
     */
    public synchronized long nextAlert(String id, long now) {
        boolean replay = id != null && cur.isPhone(id) && !cur.stopped;
        return replay ? cur.name : Math.max(lastName + 1, now);
    }

    /**
     * A ring for {@code id} (null: the watch's own ring) reached the fork under {@code alert}, from
     * {@link #nextAlert}. Called only once the start was handed to the fork, so a failed start
     * changes nothing.
     */
    public synchronized void rang(String id, long now, long alert) {
        if (alert != cur.name) {
            lastName = Math.max(lastName, alert);
            prev = cur;
            prevRinging = ringing;
            prevRingAt = ringAt;
            prevPhoneRingAt = phoneRingAt;
            cur = new Alert(id == null ? Kind.LOCAL : Kind.PHONE, id, alert, false);
        }
        ringing = true;
        ringAt = now;
        if (id != null) phoneRingAt = now;
    }

    /** {@link #nextAlert} and {@link #rang} together; returns the alert's name. */
    public synchronized long rang(String id, long now) {
        long alert = nextAlert(id, now);
        rang(id, now, alert);
        return alert;
    }

    /**
     * The fork took the start of {@code alert} but could not ring it, so it still shows what it
     * showed before: the alert that start replaced is the current one again. Returns true when the
     * phone stopped that one meanwhile and its stop, not sent then, has to be sent now.
     */
    public synchronized boolean startFailed(long alert, long now) {
        if (alert == 0) return false;
        if (alert != cur.name) {
            if (alert == prev.name) dropPrev();
            return false;
        }
        cur = prev;
        ringing = prevRinging;
        ringAt = prevRingAt;
        phoneRingAt = prevPhoneRingAt;
        dropPrev();
        if (!ringing || !cur.stopped) return false;
        ringing = false;
        stopSentAt = now;
        return true;
    }

    private void dropPrev() {
        prev = Alert.NONE;
        prevRinging = false;
    }

    /** The same ring sent again after a pause: the instants it was first sent stay. */
    public synchronized void rangAgain(long ringAt, long phoneRingAt) {
        if (ringAt > 0) this.ringAt = ringAt;
        if (phoneRingAt > 0) this.phoneRingAt = phoneRingAt;
    }

    /**
     * A phone {@code alarm/stop} for {@code id} (null or empty: any). The ring it names is over on
     * the phone, so a late action on that alert is not sent; the fork is stopped only while it
     * shows that alert.
     */
    public synchronized Stop stop(String id, long now) {
        stoppedAt = now;
        if (id != null && !id.isEmpty()) {
            if (prev.isPhone(id)) prev = prev.stop();
            if (cur.isPhone(id)) cur = cur.stop();
            if (ringing && cur.kind == Kind.LOCAL) return Stop.KEPT_LOCAL;
            if (cur.kind == Kind.PHONE && !id.equals(cur.phoneId)) return Stop.OTHER_ID;
        } else {
            prev = prev.stop();
            cur = cur.stop();
        }
        ringing = false;
        prevRinging = false; // the fork ends whatever it shows
        stopSentAt = now;
        return Stop.SENT;
    }

    /** The ring could not be resumed: it is over. */
    public synchronized void ended() {
        ringing = false;
    }

    /**
     * The user's Snooze or Dismiss on the fork's alert named {@code alert} (0: not named, the current
     * one). It goes to the owner of that alert: the current one, or the one the last ring replaced
     * (the current owner is then left alone). An action on an older alert, on one this process never
     * sent, or on a phone ring the phone has stopped is not sent. A Dismiss of the current phone
     * alert, and any action on the watch's own ring, leaves no owner; a phone Snooze keeps it, so
     * the phone alarm's later stop still matches.
     */
    public synchronized Action userAction(boolean snooze, long alert) {
        if (alert != 0 && alert != cur.name) {
            if (alert != prev.name) return new Action(Route.NONE, null);
            Alert a = prev;
            dropPrev();
            return route(a);
        }
        ringing = false;
        Alert a = cur;
        if (a.kind == Kind.LOCAL || (a.kind == Kind.PHONE && !snooze)) cur = Alert.NONE;
        return route(a);
    }

    private static Action route(Alert a) {
        switch (a.kind) {
            case PHONE: return a.stopped ? new Action(Route.NONE, null) : new Action(Route.PHONE, a.phoneId);
            case LOCAL: return new Action(Route.LOCAL, null);
            default: return new Action(Route.NONE, null);
        }
    }
}
