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

    /** A routed user action: {@link #id} and {@link #ring} are the phone alarm's for {@link Route#PHONE}, else null and 0. */
    public static final class Action {
        public final Route route;
        public final String id;
        /** The phone's name for that ring of {@link #id} (0 from an older phone bridge). */
        public final long ring;

        Action(Route route, String id, long ring) {
            this.route = route;
            this.id = id;
            this.ring = ring;
        }
    }

    /** What the bridge does about a start that failed inside the fork. */
    public static final class Failed {
        /** The phone stopped the alert that is current again; that stop was not sent then. */
        public final boolean sendStop;
        /** The ring that failed is still wanted: the bridge's own ringer rings it. */
        public final boolean ringInstead;

        Failed(boolean sendStop, boolean ringInstead) {
            this.sendStop = sendStop;
            this.ringInstead = ringInstead;
        }
    }

    /** One alert sent to the fork: its owner, its name and whether the phone has stopped its ring. */
    private static final class Alert {
        static final Alert NONE = new Alert(Kind.NONE, null, 0, 0, 0, false);
        final Kind kind;
        final String phoneId;
        /** The phone's name for the ring, since ids are reused (0 from an older phone bridge). */
        final long ring;
        /** Echoed by the fork in the user's action. 0 is never a name (an older fork names none). */
        final long name;
        /** Its last start: a replay keeps the name but is another start, which fails or not on its own. */
        final long start;
        /** A phone {@code alarm/stop} for its id arrived: the ring the user saw is over on the phone. */
        final boolean stopped;

        Alert(Kind kind, String phoneId, long ring, long name, long start, boolean stopped) {
            this.kind = kind;
            this.phoneId = phoneId;
            this.ring = ring;
            this.name = name;
            this.start = start;
            this.stopped = stopped;
        }

        boolean isPhone(String id) { return kind == Kind.PHONE && id.equals(phoneId); }
        /** The live ring {@code ring} of {@code id}, sent again. */
        boolean isRing(String id, long ring) {
            return id != null && isPhone(id) && !stopped && (ring == 0 || this.ring == 0 || ring == this.ring);
        }
        Alert stop() { return kind == Kind.PHONE ? new Alert(kind, phoneId, ring, name, start, true) : this; }
        Alert startedAgain(long start) { return new Alert(kind, phoneId, ring, name, start, stopped); }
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
    private long lastStart;
    /** The alert is sounding: set on ring, cleared on stop and on the user's action. */
    private boolean ringing;
    private long ringAt, phoneRingAt, stoppedAt, stopSentAt;

    public synchronized Kind kind() { return cur.kind; }
    public synchronized String phoneId() { return cur.phoneId; }
    public synchronized boolean ringing() { return ringing; }

    /** The current alert's name (0: none). */
    public synchronized long alert() { return cur.name; }

    /**
     * The start a stop of the current alert names: its last one, or without a current alert the last
     * start of all (0 when this process started none, so the fork may show an alert it does not know).
     */
    public synchronized long start() { return cur.start != 0 ? cur.start : lastStart; }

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
     * The name a ring for {@code id} (null: the watch's own ring) would get; {@code ring} is the
     * phone's name for that ring of the id (0: not named). A replay of a phone ring the phone has not
     * stopped keeps the name, also when another live ring took the fork in between (a sync replays
     * every live ring), so an action taken on the earlier start still names its alert. Each of the watch's own rings is another occurrence and gets its own
     * name; sending the same one again after a pause reuses {@link #alert}.
     */
    public synchronized long nextAlert(String id, long ring, long now) {
        if (cur.isRing(id, ring)) return cur.name;
        if (prev.isRing(id, ring)) return prev.name;
        return Math.max(lastName + 1, now);
    }

    /** A new identity for one start, which the fork's report of a failure names. */
    public synchronized long nextStart(long now) {
        lastStart = Math.max(lastStart + 1, now);
        return lastStart;
    }

    /**
     * A ring for {@code id} (null: the watch's own ring) reached the fork under {@code alert}, from
     * {@link #nextAlert}, by {@code start}, from {@link #nextStart}. Called only once the start was
     * handed to the fork, so one that Android refuses changes nothing.
     */
    public synchronized void rang(String id, long ring, long now, long alert, long start) {
        if (alert != cur.name) {
            Alert next = alert == prev.name ? prev.startedAgain(start)
                    : new Alert(id == null ? Kind.LOCAL : Kind.PHONE, id, ring, alert, start, false);
            lastName = Math.max(lastName, alert);
            prev = cur;
            prevRinging = ringing;
            prevRingAt = ringAt;
            prevPhoneRingAt = phoneRingAt;
            cur = next;
        } else {
            cur = cur.startedAgain(start);
        }
        ringing = true;
        ringAt = now;
        if (id != null) phoneRingAt = now;
    }

    /** {@link #nextAlert}, {@link #nextStart} and {@link #rang} together; returns the alert's name. */
    public synchronized long rang(String id, long ring, long now) {
        long alert = nextAlert(id, ring, now);
        rang(id, ring, now, alert, nextStart(now));
        return alert;
    }

    /**
     * The fork took {@code start} but could not ring its alert, so it still shows what it showed
     * before: the alert that one replaced is the current one again. A start followed by a newer one
     * of the same alert changes nothing: the newer one's own outcome counts. A ring that a later
     * ring replaced, or that the phone stopped, is over.
     */
    public synchronized Failed startFailed(long start, long now) {
        if (start == 0 || start != cur.start) {
            if (start != 0 && start == prev.start) dropPrev();
            return new Failed(false, false);
        }
        boolean wanted = !cur.stopped;
        cur = prev;
        ringing = prevRinging;
        ringAt = prevRingAt;
        phoneRingAt = prevPhoneRingAt;
        dropPrev();
        boolean stop = ringing && cur.stopped;
        if (stop) {
            ringing = false;
            stopSentAt = now;
        }
        return new Failed(stop, wanted);
    }

    /** The fork was stopped for a moment: whatever the current alert replaced is no longer showing. */
    public synchronized void paused() {
        prevRinging = false;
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
     * sent, or on a phone ring the phone has stopped is not sent. Nor is one on an older ring of the
     * watch once a newer one was snoozed: the watch keeps one snooze, the newer choice. A Dismiss of the current phone
     * alert, and any action on the watch's own ring, leaves no owner; a phone Snooze keeps it, so
     * the phone alarm's later stop still matches.
     */
    public synchronized Action userAction(boolean snooze, long alert) {
        if (alert != 0 && alert != cur.name) {
            if (alert != prev.name) return new Action(Route.NONE, null, 0);
            Alert a = prev;
            dropPrev();
            return route(a);
        }
        ringing = false;
        prevRinging = false; // the current alert did show
        Alert a = cur;
        if (a.kind == Kind.LOCAL && snooze && prev.kind == Kind.LOCAL) dropPrev();
        if (a.kind == Kind.LOCAL || (a.kind == Kind.PHONE && !snooze)) cur = Alert.NONE;
        return route(a);
    }

    private static Action route(Alert a) {
        switch (a.kind) {
            case PHONE: return a.stopped ? new Action(Route.NONE, null, 0) : new Action(Route.PHONE, a.phoneId, a.ring);
            case LOCAL: return new Action(Route.LOCAL, null, 0);
            default: return new Action(Route.NONE, null, 0);
        }
    }
}
