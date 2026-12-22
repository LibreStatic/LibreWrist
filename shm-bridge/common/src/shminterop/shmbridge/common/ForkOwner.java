package shminterop.shmbridge.common;

import java.util.ArrayList;
import java.util.List;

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

    /** One alert sent to the fork: its owner, its names and what is known to have happened to it. */
    private static final class Alert {
        final Kind kind;
        final String phoneId;
        /** The phone's name for the ring, since ids are reused (0 from an older phone bridge). */
        final long ring;
        /** Echoed by the fork in the user's action. 0 is never a name (an older fork names none). */
        final long name;
        /** Its last start: a replay keeps the name but is another start, which fails or not on its own. */
        long start;
        /** Set on ring, cleared when it is stopped in the fork and on the user's action. */
        boolean ringing;
        /** A phone {@code alarm/stop} for its id arrived: the ring the user saw is over on the phone. */
        boolean stopped;
        /** When a later start took over (0: it is the current one). */
        long replacedAt;
        /** A later alert is known to have shown, or the fork was stopped: this one no longer shows. */
        boolean gone;

        Alert(Kind kind, String phoneId, long ring, long name) {
            this.kind = kind;
            this.phoneId = phoneId;
            this.ring = ring;
            this.name = name;
        }

        boolean isPhone(String id) { return kind == Kind.PHONE && id.equals(phoneId); }
        /** The live ring {@code ring} of {@code id}, sent again. */
        boolean isRing(String id, long ring) {
            return id != null && isPhone(id) && !stopped && (ring == 0 || this.ring == 0 || ring == this.ring);
        }
    }

    /**
     * How long an alert is kept after a later start took over. A failure report and a user action
     * arrive well within it, so by then the later one did show and nothing names this one any more.
     */
    static final long KEEP_MS = 60_000L;

    /**
     * The alerts that a user action, a replay or a failure report can still name, by the order of
     * their last start. An alert leaves when its action is handled, its start failed, or a later
     * start took over {@link #KEEP_MS} ago.
     */
    private final List<Alert> alerts = new ArrayList<>();
    /** The alert the bridge takes for the one showing: the last start that did not fail, null if none. */
    private Alert cur;
    /** The last name and start given: they only grow. */
    private long lastName, lastStart;
    /** The last alert the user ended while it was the current one, so it did show. */
    private long endedAlert, endedStart;
    /** The last start whose ring the bridge's own ringer rang instead. */
    private long insteadStart;
    private long ringAt, phoneRingAt, stoppedAt, stopSentAt;

    public synchronized Kind kind() { return cur == null ? Kind.NONE : cur.kind; }
    public synchronized String phoneId() { return cur == null ? null : cur.phoneId; }

    /** The current alert is sounding, as far as the bridge knows (the fork does not report its timeout). */
    public synchronized boolean ringing() { return cur != null && cur.ringing; }

    /** The current alert's name (0: none). */
    public synchronized long alert() { return cur == null ? 0 : cur.name; }

    /** The current alert's last start (0: none). */
    public synchronized long start() { return cur == null ? 0 : cur.start; }

    /**
     * The alert and the start that a stop sent now ends: the current one's, or without a current
     * alert those of the last one the user ended (nothing of this process shows, and a late stop must
     * not end a newer alert). 0 and 0 when there is neither: the fork may show an alert from before a
     * process death, and the stop ends whatever shows. A start that failed changes neither.
     */
    public synchronized long stopAlert() { return cur == null ? endedAlert : cur.name; }
    public synchronized long stopStart() { return cur == null ? endedStart : cur.start; }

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
        if (ringing() && cur.kind == Kind.PHONE) return false;
        return now - stopSentAt >= STOP_SETTLE_MS;
    }

    /**
     * The name a ring for {@code id} (null: the watch's own ring) would get; {@code ring} is the
     * phone's name for that ring of the id (0: not named). A replay of a phone ring the phone has not
     * stopped keeps the name, also when other live rings took the fork in between (a sync replays
     * every live ring), so an action taken on the earlier start still names its alert. Each of the
     * watch's own rings is another occurrence and gets its own name; sending the same one again after
     * a pause reuses {@link #alert}.
     */
    public synchronized long nextAlert(String id, long ring, long now) {
        for (int i = alerts.size() - 1; i >= 0; i--) {
            if (alerts.get(i).isRing(id, ring)) return alerts.get(i).name;
        }
        return Math.max(lastName + 1, now);
    }

    /** A new identity for one start, which the fork's report of a failure and a stop name. */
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
        Alert a = named(alert);
        if (a == null) a = new Alert(id == null ? Kind.LOCAL : Kind.PHONE, id, ring, alert);
        else alerts.remove(a);
        a.start = start;
        a.ringing = true;
        a.gone = false;
        a.replacedAt = 0;
        if (cur != null && cur != a) cur.replacedAt = now;
        alerts.removeIf(x -> x.replacedAt > 0 && now - x.replacedAt > KEEP_MS);
        alerts.add(a);
        cur = a;
        lastName = Math.max(lastName, alert);
        ringAt = now;
        if (id != null) phoneRingAt = now;
    }

    /** {@link #nextAlert}, {@link #nextStart} and {@link #rang} together; returns the alert's name. */
    public synchronized long rang(String id, long ring, long now) {
        long alert = nextAlert(id, ring, now);
        rang(id, ring, now, alert, nextStart(now));
        return alert;
    }

    /** Whether {@code alert} can still become the current one or be named. */
    public synchronized boolean knows(long alert) { return named(alert) != null; }

    private Alert named(long name) {
        for (Alert a : alerts) if (a.name == name) return a;
        return null;
    }

    /** Only the current alert can show from now on: a failed start does not bring an older one back. */
    private void othersGone() {
        for (Alert a : alerts) if (a != cur) a.gone = true;
    }

    /**
     * The fork took {@code start} but could not ring its alert, so it still shows what it showed
     * before: the last alert whose own start did not fail either is the current one again. A start
     * followed by a newer one of the same alert changes nothing: the newer one's own outcome counts.
     * A ring that a later ring replaced, that the phone stopped or that the user acted on is over.
     */
    public synchronized Failed startFailed(long start, long now) {
        Alert failed = null;
        for (Alert a : alerts) if (a.start == start) failed = a;
        if (failed == null) return new Failed(false, false);
        alerts.remove(failed);
        if (failed != cur) return new Failed(false, false);
        cur = null;
        for (Alert a : alerts) if (!a.gone) cur = a;
        if (cur != null) cur.replacedAt = 0;
        boolean stop = ringing() && cur.stopped;
        if (stop) {
            cur.ringing = false;
            stopSentAt = now;
        }
        // Reports can arrive in another order: a later ring that already rings instead stays.
        boolean instead = failed.ringing && failed.start > insteadStart;
        if (instead) insteadStart = failed.start;
        return new Failed(stop, instead);
    }

    /** The fork was stopped for a moment: whatever the current alert replaced is no longer showing. */
    public synchronized void paused() {
        othersGone();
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
        boolean any = id == null || id.isEmpty();
        for (Alert a : alerts) if (a.kind == Kind.PHONE && (any || a.isPhone(id))) a.stopped = true;
        if (!any && cur != null) {
            if (cur.kind == Kind.LOCAL && cur.ringing) return Stop.KEPT_LOCAL;
            if (cur.kind == Kind.PHONE && !cur.isPhone(id)) return Stop.OTHER_ID;
        }
        if (cur != null) cur.ringing = false;
        stopSentAt = now;
        return Stop.SENT;
    }

    /** The ring could not be resumed: it is over. */
    public synchronized void ended() {
        if (cur != null) cur.ringing = false;
    }

    /**
     * The user's Snooze or Dismiss on the fork's alert named {@code alert} (0: not named, the current
     * one). It goes to the owner of that alert, and leaves the current one alone if that is another.
     * An action on an alert already handled, on one this process never sent, or on a phone ring the
     * phone has stopped is not sent. Nor is one on an older ring of the watch once a newer one was
     * snoozed: the watch keeps one snooze, the newer choice. A Dismiss of the current phone alert, and
     * any action on the watch's own ring, leaves no owner; a phone Snooze keeps it, so the phone
     * alarm's later stop still matches.
     */
    public synchronized Action userAction(boolean snooze, long alert) {
        Alert a = alert == 0 ? cur : named(alert);
        if (a == null) return new Action(Route.NONE, null, 0);
        if (a.kind == Kind.LOCAL && snooze) {
            alerts.removeIf(x -> x.kind == Kind.LOCAL && x.name < a.name);
        }
        a.ringing = false;
        if (a != cur) {
            alerts.remove(a);
        } else {
            othersGone(); // the current alert did show
            if (a.kind == Kind.LOCAL || !snooze) {
                alerts.remove(a);
                cur = null;
                endedAlert = a.name;
                endedStart = a.start;
            }
        }
        if (a.kind == Kind.LOCAL) return new Action(Route.LOCAL, null, 0);
        return a.stopped ? new Action(Route.NONE, null, 0) : new Action(Route.PHONE, a.phoneId, a.ring);
    }
}
