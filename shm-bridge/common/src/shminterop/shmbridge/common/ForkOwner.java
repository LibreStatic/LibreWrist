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

    private Kind kind = Kind.NONE;
    private String phoneId;
    /**
     * Names the alert of the last ring: the fork echoes it in the user's action, which may reach the
     * bridge after the next ring took the fork. 0 is never an alert (an older fork names none).
     */
    private long alert;
    /** The owner of the alert the last ring replaced, which a late action may still name. */
    private Kind prevKind = Kind.NONE;
    private String prevPhoneId;
    private long prevAlert;
    /** The alert is sounding: set on ring, cleared on stop and on the user's action. */
    private boolean ringing;
    private long ringAt, phoneRingAt, stoppedAt, stopSentAt;

    public synchronized Kind kind() { return kind; }

    public synchronized String phoneId() { return phoneId; }

    public synchronized boolean ringing() { return ringing; }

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
        if (ringing && kind == Kind.PHONE) return false;
        return now - stopSentAt >= STOP_SETTLE_MS;
    }

    /**
     * A ring is sent to the fork: {@code id} is the phone alarm's, null for the watch's own ring.
     * Returns the alert's name, which goes to the fork with the start.
     */
    public synchronized long rang(String id, long now) {
        prevKind = kind;
        prevPhoneId = phoneId;
        prevAlert = alert;
        alert = Math.max(alert + 1, now);
        kind = id == null ? Kind.LOCAL : Kind.PHONE;
        phoneId = id;
        ringing = true;
        ringAt = now;
        if (id != null) phoneRingAt = now;
        return alert;
    }

    /** The same ring sent again after a pause: the instants it was first sent stay. */
    public synchronized void rangAgain(long ringAt, long phoneRingAt) {
        if (ringAt > 0) this.ringAt = ringAt;
        if (phoneRingAt > 0) this.phoneRingAt = phoneRingAt;
    }

    /** A phone {@code alarm/stop} for {@code id} (null or empty: any). */
    public synchronized Stop stop(String id, long now) {
        stoppedAt = now;
        if (id != null && !id.isEmpty()) {
            if (ringing && kind == Kind.LOCAL) return Stop.KEPT_LOCAL;
            if (kind == Kind.PHONE && !id.equals(phoneId)) return Stop.OTHER_ID;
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
     * one). A Dismiss of a phone alert, and any action on the watch's own ring, leaves no owner; a
     * phone Snooze keeps it, so the phone alarm's later stop still matches. An action on the alert
     * the last ring replaced goes to that alert's owner and leaves the current one alone; an action
     * on an older alert, or one this process never sent, is ignored.
     */
    public synchronized Action userAction(boolean snooze, long alert) {
        if (alert != 0 && alert != this.alert) {
            if (alert != prevAlert || prevKind == Kind.NONE) return new Action(Route.NONE, null);
            Kind k = prevKind;
            String id = prevPhoneId;
            prevKind = Kind.NONE;
            prevPhoneId = null;
            return k == Kind.PHONE ? new Action(Route.PHONE, id) : new Action(Route.LOCAL, null);
        }
        ringing = false;
        switch (kind) {
            case PHONE: {
                String id = phoneId;
                if (!snooze) {
                    kind = Kind.NONE;
                    phoneId = null;
                }
                return new Action(Route.PHONE, id);
            }
            case LOCAL:
                kind = Kind.NONE;
                return new Action(Route.LOCAL, null);
            default:
                return new Action(Route.NONE, null);
        }
    }
}
