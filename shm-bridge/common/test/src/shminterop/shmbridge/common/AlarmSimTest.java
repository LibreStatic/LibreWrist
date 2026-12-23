package shminterop.shmbridge.common;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

import shminterop.shmbridge.alarm.ShownAlert;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;

/**
 * Deterministic simulation of the alarm path across both bridges, checked against an independent
 * reference model ({@code docs/alarm-state-machine.md}).
 *
 * <p>The code under test is the real {@link AlarmNextPublisher} (phone), {@link AlarmCore} (watch)
 * and {@link ForkOwner} (fork). Around it: the phone's Clock app and Android's next alarm clock
 * (with Xiaomi's lagging setting), an ordered link that refuses sends, drops queued frames on a
 * disconnect and reconnects with a hello, the watch's persistence (one commit per event) and
 * {@code AlarmManager} (refusals, delivery jitter, receiver delays, duplicate deliveries, intents
 * whose extras were updated before delivery), process deaths at the commit points, reboots, the
 * Samsung Alarm fork's single alert (with its delayed stop) and {@code AlarmRinger}. The glue the
 * adapters run on Android ({@code CommsHub.readAlarmNext}, {@code AlarmMirror}, {@code AlarmFork})
 * is mirrored here line for line; the decisions come from the classes above.</p>
 *
 * <p>The reference model only reads environment-level records (what the watch received, which fire
 * the platform delivered and when, what the user did, what rang) and decides from the written
 * rules what had to ring. It never reads {@link AlarmCore.State}.</p>
 */
public final class AlarmSimTest {

    static final long S = 1000L, MIN = 60 * S, H = 60 * MIN, DAY = 24 * H;
    static final long G = AlarmSlot.GRACE_MS;
    static final long T0 = 1_800_000_000_000L;
    static final int RC_PHONE = 1, RC_SNOOZE = 3;
    /** Longest a fire may wait in the platform plus the receiver, in this simulation. */
    static final long MAX_DELIVERY = 4 * S;

    // ------------------------------------------------------------------ records for the model

    enum K { NEXT, RING_IN, SNOOZE, RECEIVER, LOCAL_RING, CRASH, REFUSED_ARM, OFF, BOOT, RINGER_ON, RINGER_OFF, START_FAILED, START_SENT }

    static final class Rec {
        final K k;
        final long at, v;

        Rec(K k, long at, long v) {
            this.k = k;
            this.at = at;
            this.v = v;
        }

        @Override public String toString() { return k + "@" + (at - T0) + (v != 0 ? ":" + (v > T0 / 2 ? v - T0 : v) : ""); }
    }

    // ------------------------------------------------------------------ simulator

    static final class Sim {
        final Random rnd;
        final boolean fork, xiaomi;
        long now = T0;
        private long seq;
        private final PriorityQueue<long[]> q = new PriorityQueue<>((a, b) ->
                a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        private final Map<Long, Runnable> tasks = new HashMap<>();
        final List<Rec> trace = new ArrayList<>();
        final List<String> violations = new ArrayList<>();

        // knobs
        double pRefuseSend = 0.05, pCrash = 0.03, pDup = 0.05, pUpdatedExtras = 0.03, pRingFrameLost = 0;
        /** The simulated user reacts to alerts (off in the scripted sequences, which act themselves). */
        boolean autoUser = true;
        /** The next dispatched fire reaches the receiver at this time (-1: random). */
        long forcedReceiverAt = -1;
        /** The fork's next user action reaches the bridge this long after the tap (-1: random). */
        long forcedActionDelay = -1;
        /** A start handed to the fork fails inside it (Samsung's alarm service does not start). */
        double pStartFail = 0.02;
        boolean failNextStart;
        /** The fork's reports of failed starts never arrive, and how long the next one takes (-1: random). */
        boolean loseFailReports;
        long forcedReportDelay = -1;
        long forcedStartDelay = -1;
        /** When the newest of the watch's rings whose Snooze was handled had started. */
        long snoozedStartedAt = Long.MIN_VALUE;
        /** When each owner of the ringer took it. */
        final Map<Long, Long> ringerSince = new HashMap<>();

        // phone: the Clock app's real next ring, Android's view of it and Xiaomi's setting
        long truth, reported, vendor = -1;
        /** Another app's alarm clock, or one without a show intent, that Android may report instead (0: none). */
        long other;
        final AlarmNextPublisher pub = new AlarmNextPublisher();
        int retryTok, followTok;
        String phoneRingId;
        /** The live ring's name: the Clock app may reuse its id for the next one. */
        long phoneRing;
        int ringSeq, truthGen;
        long truthChangedAt;

        // link
        boolean up;
        int linkGen;
        long lastToWatch, lastToPhone;

        // watch
        boolean deviceOn = true, alive = true, refusing;
        AlarmCore.State disk = new AlarmCore.State();
        final Map<Integer, long[]> armed = new HashMap<>(); // rc -> {fireAt, extra, gen}
        int armGen;
        ForkOwner owner = new ForkOwner();
        long crashedAt = -1;
        /** Process deaths and reboots so far: an action sent before one reaches a bridge that lost its owner. */
        int deaths;

        // fork app (ground truth of its single alert) and AlarmRinger
        int screenKind; // 0 none, 1 local, 2 phone
        String screenId;
        long screenStartedAt;
        int screenGen;
        long screenRing;
        /** The fork's own record of what it shows: the real class. */
        final ShownAlert shown = new ShownAlert();
        /** A stop's broadcast reaches the fork late, past the bridge's own 2.5 s wait (-1: random). */
        long forcedStopDelay = -1;
        /** When the phone ended each ring (its alarm/stop reached the watch), by id and ring. */
        final Map<String, Long> phoneStopAt = new HashMap<>();
        boolean screenAliveAcrossCrash;
        boolean ringerOn;
        /** The ringer's record of whose ring it sounds: the real class. */
        RingerOwner ringer = new RingerOwner();
        /** What the ringer's screen shows: the owner whose button the user presses. */
        RingerOwner.Owner ringerShown;
        int ringerGen;
        /** The next ringer button press is handled this long after it (-1: random). */
        long forcedPressDelay = -1;

        Sim(long seed, boolean fork, boolean xiaomi) {
            this.rnd = new Random(seed);
            this.fork = fork;
            this.xiaomi = xiaomi;
            if (xiaomi) vendor = 0;
        }

        // ---- scheduler

        void at(long when, Runnable r) {
            long id = seq++;
            tasks.put(id, r);
            q.add(new long[]{Math.max(when, now), id});
        }

        void runUntil(long end) {
            while (!q.isEmpty() && q.peek()[0] <= end) {
                long[] e = q.poll();
                now = e[0];
                tasks.remove(e[1]).run();
            }
            now = Math.max(now, end);
        }

        long rand(long lo, long hi) { return lo + (long) (rnd.nextDouble() * (hi - lo)); }

        boolean chance(double p) { return rnd.nextDouble() < p; }

        void rec(K k, long v) { trace.add(new Rec(k, now, v)); }

        void violation(String what) { violations.add((now - T0) + " ms: " + what); }

        // ---- phone: Clock app and Android

        long androidReported() {
            if (truth <= 0) return 0;
            if (!xiaomi) return truth;
            // Xiaomi registers the silent Bedtime reminder, 90 min before the ring, as the alarm clock.
            long bed = truth - 90 * MIN;
            return bed > now ? bed : truth;
        }

        /** The user (or the Clock app) changes the next ring; Android's callback follows. */
        void setTruth(long t) {
            truth = t;
            truthChangedAt = now;
            final int g = ++truthGen;
            // Xiaomi writes its setting before Android's callback here. A setting written later without
            // a callback is the accepted stale-setting limitation, outside these runs (scripted below
            // for the case the follow-up read covers).
            if (xiaomi) vendor = t;
            at(now + (xiaomi ? rand(0, 3 * S) : 0) + rand(0, 300), this::phoneCallback);
            if (t > 0) scheduleBedtimeEdge(t);
            if (t > now) at(t, () -> { if (g == truthGen) phoneRings(t); });
        }

        void scheduleBedtimeEdge(long t) {
            if (xiaomi && t - 90 * MIN > now) {
                at(t - 90 * MIN, () -> { if (truth == t) phoneCallback(); });
            }
        }

        void phoneCallback() {
            reported = androidReported();
            phoneRead(false);
        }

        /** Another app sets an alarm clock for {@code t}; it is gone once it fires. */
        void otherAlarm(long t) {
            other = t;
            phoneCallback();
            at(t, this::phoneCallback);
        }

        /** {@code CommsHub.readAlarmNext}, with the Android reads replaced by the simulated ones. */
        void phoneRead(boolean timer) {
            if (!timer) pub.requested();
            long rep = androidReported();
            long t;
            if (other > now && (rep <= 0 || other <= rep)) {
                // Android names no Clock app: only Xiaomi's setting tells its next ring.
                long behind = AlarmWindow.behindAnother(other, vendor, now);
                rep = behind < 0 ? 0 : other;
                t = Math.max(0, behind);
            } else {
                // No alarm clock at all: null, whatever Xiaomi's setting says.
                t = rep <= 0 ? 0 : xiaomi ? AlarmWindow.realTrigger(rep, vendor) : rep;
            }
            AlarmNextPublisher.Step st = pub.read(timer, rep, t, now);
            retryTok++;
            if (st.cancelFollowUp) followTok++;
            if (st.retryIn >= 0) {
                final int tok = retryTok;
                at(now + st.retryIn, () -> { if (tok == retryTok) phoneRead(true); });
                return;
            }
            if (st.followUpIn >= 0) {
                final int tok = followTok;
                at(now + st.followUpIn, () -> { if (tok == followTok) phoneRead(true); });
            }
            if (!st.send) return;
            final long v = st.t;
            if (sendToWatch(() -> watchNext(v))) pub.accepted(v);
        }

        void phoneRings(long t) {
            if (truth != t) return;
            final String id = chance(0.5) ? "clock" : "r" + ringSeq;
            ringSeq++;
            if (id.equals(phoneRingId)) phoneRingEnds(id, phoneRing);
            final long ring = now;
            phoneRingId = id;
            phoneRing = ring;
            if (!chance(pRingFrameLost)) sendToWatch(() -> watchPhoneRing(id, ring));
            // The Clock app moves its next alarm on as soon as it fires.
            setTruth(chance(0.7) ? t + DAY : 0);
            at(now + rand(30 * S, 10 * MIN), () -> phoneRingEnds(id, ring));
        }

        void phoneRingEnds(String id, long ring) {
            if (!id.equals(phoneRingId) || ring != phoneRing) return;
            phoneRingId = null;
            sendToWatch(() -> watchPhoneStop(id, ring));
        }

        /**
         * {@code alarm/snooze} or {@code alarm/dismiss} from the watch, naming {@code named}; the
         * user acted on {@code meant} (-1: a bridge that restarted, or a script, does not say).
         */
        void phoneAction(String id, long named, long meant, boolean snooze) {
            // As CommsHub: RingBook.check for the ring that is live now.
            if (!id.equals(phoneRingId) || named != 0 && named != phoneRing) return;
            if (meant >= 0 && meant != phoneRing) violation("an action on ring " + meant + " reached a later ring of " + id);
            if (snooze) setTruth(now + AlarmCore.SNOOZE_MS);
            phoneRingEnds(id, phoneRing);
        }

        // ---- link

        boolean sendToWatch(Runnable deliver) {
            if (!up || chance(pRefuseSend)) return false;
            final int g = linkGen;
            long when = Math.max(now + rand(20, 600), lastToWatch + 1);
            lastToWatch = when;
            at(when, () -> { if (g == linkGen && up) deliver.run(); });
            return true;
        }

        boolean sendToPhone(Runnable deliver) {
            if (!up) return false;
            final int g = linkGen;
            long when = Math.max(now + rand(20, 600), lastToPhone + 1);
            lastToPhone = when;
            at(when, () -> { if (g == linkGen && up) deliver.run(); });
            return true;
        }

        void linkDown() {
            up = false;
            linkGen++;
        }

        void linkUp() {
            if (up || !alive || !deviceOn) return;
            up = true;
            linkGen++;
            // The watch's hello: the phone answers with its state, alarm/next included.
            at(now + rand(50, 400), () -> {
                if (!up) return;
                phoneRead(false);
                // The state sync replays the live ring.
                final String id = phoneRingId;
                final long ring = phoneRing;
                if (id != null) sendToWatch(() -> watchPhoneRing(id, ring));
            });
        }

        // ---- watch: AlarmMirror

        boolean crashPoint() {
            if (!chance(pCrash)) return false;
            die(1);
            return true;
        }

        /** The bridge process dies: {@code inEvent} 1 at a commit point inside an event, 0 between events. */
        void die(long inEvent) {
            rec(K.CRASH, inEvent);
            crashedAt = now;
            deaths++;
            alive = false;
            linkDown();
            ringerStop();
            ringer = new RingerOwner();
            owner = new ForkOwner();
            if (screenKind != 0) screenAliveAcrossCrash = true;
            // The companion link brings the process back while the phone is around.
            at(now + rand(2 * S, 60 * S), () -> {
                if (!deviceOn) return;
                alive = true;
                linkUp();
            });
        }

        void ensureProcess() { alive = true; }

        void receiverDelayOverride(long at) { forcedReceiverAt = at; }

        void commit(AlarmCore.State s) { disk = s.copy(); }

        void arm(AlarmCore.State s) {
            armSlot(RC_PHONE, AlarmCore.armAt(s.t));
            armSlot(RC_SNOOZE, AlarmCore.armAt(s.snooze));
        }

        void armSlot(int rc, long fire) {
            if (fire <= 0) {
                armed.remove(rc);
                return;
            }
            if (refusing) {
                rec(K.REFUSED_ARM, fire);
                return;
            }
            final int g = ++armGen;
            armed.put(rc, new long[]{fire, fire, g});
            at(Math.max(fire, now) + rand(0, 300), () -> dispatch(rc, g));
        }

        void dispatch(int rc, int g) {
            long[] a = armed.get(rc);
            if (!deviceOn || a == null || a[2] != g) return;
            armed.remove(rc);
            final long extra = a[1];
            long delay = rand(0, MAX_DELIVERY - 300);
            if (forcedReceiverAt >= 0) {
                delay = forcedReceiverAt - now;
                forcedReceiverAt = -1;
            }
            at(now + delay, () -> receiver(extra));
            if (chance(pDup)) at(now + delay + rand(0, 2 * S), () -> receiver(extra));
            if (chance(pUpdatedExtras)) {
                // The intent's extras were updated for a newer arming before this delivery.
                long[] cur = armed.get(rc == RC_PHONE ? RC_SNOOZE : RC_PHONE);
                if (cur != null) at(now + delay, () -> receiver(cur[1]));
            }
        }

        void receiver(long extra) {
            if (!deviceOn) return;
            ensureProcess();
            rec(K.RECEIVER, extra);
            AlarmCore.State s = disk.copy();
            AlarmCore.FireResult r = AlarmCore.fire(s, extra, now, ringerOn, owner.phoneRingAt());
            if (r.kind == AlarmCore.Fire.DROPPED) return;
            commit(s);
            if (crashPoint()) return;
            arm(s);
            if (r.kind != AlarmCore.Fire.RING) return;
            if (crashPoint()) return;
            localRing(extra);
        }

        void watchNext(long v) {
            rec(K.NEXT, v);
            AlarmCore.State s = disk.copy();
            AlarmCore.phoneUpdate(s, v, now);
            commit(s);
            if (crashPoint()) return;
            arm(s);
        }

        void watchSnooze() { watchSnooze(now, now); }

        /** A Snooze of the watch-only ring {@code ring}, which started at {@code startedAt}. */
        void watchSnooze(long ring, long startedAt) {
            AlarmCore.State s = disk.copy();
            // F3. The watch keeps one snooze, the newest ring's: an older ring's is ignored while that is pending.
            boolean outdated = startedAt < snoozedStartedAt && s.snooze > 0;
            boolean taken = AlarmCore.snooze(s, ring, now);
            if (taken == outdated) violation("a Snooze of the ring from " + (startedAt - T0) + (taken ? " replaced a newer one" : " was lost"));
            if (!taken) return;
            snoozedStartedAt = startedAt;
            rec(K.SNOOZE, 0);
            commit(s);
            if (crashPoint()) return;
            arm(s);
        }

        void watchRearm() {
            AlarmCore.State s = disk.copy();
            AlarmCore.rearm(s, now);
            commit(s);
            if (crashPoint()) return;
            arm(s);
        }

        void watchPhoneRing(String id) { watchPhoneRing(id, 0); }

        void watchPhoneRing(String id, long ring) {
            rec(K.RING_IN, 0);
            AlarmCore.State s = disk.copy();
            AlarmCore.phoneRing(s, now);
            commit(s);
            if (fork) {
                forkShow(2, id, ring, owner.rang(id, ring, now), 0);
            } else {
                ringerStart(true, id, ring);
            }
        }

        void watchPhoneStop(String id) { watchPhoneStop(id, 0); }

        /** {@code ring}: which ring of the id ended (the frame does not say). */
        void watchPhoneStop(String id, long ring) {
            phoneStopAt.put(id + "/" + ring, now);
            if (fork) {
                int sentForGen = screenGen;
                boolean onScreen = screenKind == 2 && id.equals(screenId) && ring == screenRing;
                if (owner.stop(id, now) == ForkOwner.Stop.SENT) forkStop(sentForGen, id, owner.stopAlert(), owner.stopStart());
                // F4. Whatever was started since, the alert of the ring that ended goes away.
                if (onScreen && !screenAliveAcrossCrash) {
                    at(now + 10 * S, () -> {
                        if (screenGen == sentForGen && screenKind != 0 && !screenAliveAcrossCrash) {
                            violation("phone alert " + id + " still on screen after its stop");
                        }
                    });
                }
            }
            ringerStopFromPhone(id);
        }

        void localRing() { localRing(0); }

        /** {@code LOCAL_RING} is recorded only once something sounds. */
        void localRing(long fire) {
            if (fork && owner.freeForLocal(now)) {
                // F2. After a process death the bridge no longer knows the fork's owner (pre-existing, excused).
                boolean over = phoneStopAt.getOrDefault(screenId + "/" + screenRing, Long.MIN_VALUE) >= screenStartedAt;
                if (screenKind == 2 && !over && !screenAliveAcrossCrash) violation("local ring took over phone alert " + screenId);
                forkShow(1, null, 0, owner.rang(null, 0, now), fire);
            } else {
                rec(K.LOCAL_RING, fire);
                ringerStart(false, null, 0);
            }
        }

        // ---- fork app

        /** The start the bridge just recorded ({@link ForkOwner#start}) reaches the fork. */
        void forkShow(int kind, String id, long ring, long alert, long fire) {
            final long start = owner.start();
            // The activity start and a stop's broadcast travel apart: either can arrive first.
            final long travel = forcedStartDelay >= 0 ? forcedStartDelay : chance(0.05) ? rand(10, 300) : 0;
            forcedStartDelay = -1;
            final int sentDeaths = deaths;
            if (travel == 0) forkStart(kind, id, ring, alert, start, fire, false);
            else {
                if (kind == 1) rec(K.START_SENT, fire);
                at(now + travel, () -> forkStart(kind, id, ring, alert, start, fire, deaths != sentDeaths));
            }
        }

        /** {@code sinceDied}: the bridge process died while the start was on its way, so the new one does not know it. */
        void forkStart(int kind, String id, long ring, long alert, long start, long fire, boolean sinceDied) {
            if (!shown.mayStart(alert, start)) {
                if (shown.skipped(alert) && !loseFailReports) at(now + rand(10, 300), () -> forkStartFailed(kind, id, ring, start, fire));
                return;
            }
            if (failNextStart || chance(pStartFail)) {
                failNextStart = false;
                // The alert on screen stays. The fork reports a name it did not already show.
                if (kind == 1) rec(K.START_FAILED, fire);
                final long delay = forcedReportDelay >= 0 ? forcedReportDelay : rand(10, 300);
                forcedReportDelay = -1;
                boolean report = shown.failed(alert, start);
                if (report && !loseFailReports) at(now + delay, () -> forkStartFailed(kind, id, ring, start, fire));
                return;
            }
            if (kind == 1) rec(K.LOCAL_RING, fire);
            screenKind = kind;
            shown.started(alert, start);
            screenId = id;
            screenRing = ring;
            screenStartedAt = now;
            screenAliveAcrossCrash = sinceDied;
            final int g = ++screenGen;
            if (!autoUser) return;
            // The user reacts to this alert, or it times out after about 5 min.
            long react = rand(5 * S, 8 * MIN);
            if (react < 5 * MIN) {
                final boolean snooze = chance(0.6);
                at(now + react, () -> forkUserAction(g, snooze));
            } else {
                at(now + 5 * MIN, () -> { if (screenGen == g) { screenKind = 0; shown.acted(); } });
            }
        }

        /** A ring sent to the fork by the script, started at {@code startedAt}. */
        void forkShowAt(int kind, String id, long startedAt) {
            boolean auto = autoUser;
            autoUser = false;
            forkShow(kind, id, 0, owner.rang(id, 0, now), 0);
            autoUser = auto;
            screenStartedAt = startedAt;
        }

        /** The fork's report of a failed start reaches the bridge. */
        void forkStartFailed(int kind, String id, long ring, long start, long fire) {
            if (!deviceOn) return;
            ensureProcess();
            ForkOwner.Failed f = owner.startFailed(start, now);
            if (f.sendStop) forkStop(screenGen, owner.phoneId(), owner.stopAlert(), owner.stopStart());
            if (f.ringInstead) {
                if (kind == 1) rec(K.LOCAL_RING, fire);
                ringerStart(kind == 2, id, ring);
            }
        }

        /** The fork carries a stop out up to 2 s after its last start, only on the start it names. */
        void forkStop(int sentForGen, String id, long alert, long start) {
            long delivery = forcedStopDelay >= 0 ? forcedStopDelay : chance(0.05) ? rand(S, 5 * S) : 0;
            forcedStopDelay = -1;
            at(now + delivery, () -> at(Math.max(now, screenStartedAt + 2 * S), () -> {
                if (!shown.stop(alert, start) || screenKind == 0) return;
                if (!screenAliveAcrossCrash) { // F1
                    if (screenKind == 1) violation("phone stop " + id + " ended the watch's own ring");
                    else if (!id.equals(screenId)) violation("phone stop " + id + " ended phone alert " + screenId);
                    else if (screenGen != sentForGen) violation("delayed stop ended a newer alert");
                }
                screenKind = 0;
            }));
        }

        void forkUserAction(int g, boolean snooze) {
            if (screenGen != g || screenKind == 0) return;
            int kind = screenKind;
            String id = screenId;
            long ring = screenRing;
            long alert = shown.alert();
            long startedAt = screenStartedAt;
            shown.acted();
            screenKind = 0;
            // The fork's broadcast reaches the bridge later: a ring may take the fork meanwhile.
            final boolean knownAtTap = !screenAliveAcrossCrash;
            final int deathsAtTap = deaths;
            long delay = forcedActionDelay >= 0 ? forcedActionDelay
                    : chance(0.9) ? rand(10, 300) : rand(300, 3 * S);
            forcedActionDelay = -1;
            at(now + delay, () -> forkActionArrives(kind, id, ring, alert, startedAt, snooze, knownAtTap && deaths == deathsAtTap));
        }

        void forkActionArrives(int kind, String id, long ring, long alert, long startedAt, boolean snooze, boolean known) {
            if (!deviceOn) return;
            ensureProcess(); // the fork's broadcast starts the bridge
            ForkOwner.Action a = owner.userAction(snooze, alert);
            if (kind == 1 && known && a.route != ForkOwner.Route.LOCAL) violation("local alert's action routed to " + a.route);
            // A phone alert's action goes to that phone alarm, unless the phone already ended the
            // ring the user saw: sending it then could reach a later ring under the same id.
            boolean ended = phoneStopAt.getOrDefault(id + "/" + ring, Long.MIN_VALUE) >= startedAt;
            if (kind == 2 && known && ended && a.route != ForkOwner.Route.NONE) {
                violation("phone alert " + id + "'s action sent after the phone ended its ring");
            }
            if (kind == 2 && known && !ended && (a.route != ForkOwner.Route.PHONE || !id.equals(a.id) || a.ring != ring)) {
                violation("phone alert " + id + "'s action routed to " + a.route + " " + a.id);
            }
            if (a.route == ForkOwner.Route.LOCAL && snooze) watchSnooze(a.ring, startedAt);
            if (a.route == ForkOwner.Route.PHONE) {
                final String pid = a.id;
                final long named = a.ring;
                sendToPhone(() -> phoneAction(pid, named, known && kind == 2 ? ring : -1, snooze));
            }
        }

        // ---- AlarmRinger (its own origin and id rules)

        void ringerStart(boolean phone, String id, long ring) {
            boolean start = ringer.ring(phone, id, ring, now);
            ringerShown = ringer.current();
            ringerSince.putIfAbsent(ringerShown.number, now);
            if (!start) return;
            ringerOn = true;
            rec(K.RINGER_ON, 0);
            final int g = ++ringerGen;
            if (!autoUser) return;
            long react = rand(5 * S, 12 * MIN);
            if (react < AlarmRingerTimeout.MAX_RING_MS) {
                final boolean snooze = chance(0.6);
                at(now + react, () -> ringerUserAction(g, snooze));
            } else {
                at(now + AlarmRingerTimeout.MAX_RING_MS, () -> { if (ringerGen == g) ringerStop(); });
            }
        }

        void ringerStop() {
            if (!ringerOn) return;
            ringerOn = false;
            ringer.silenced();
            ringerGen++;
            rec(K.RINGER_OFF, 0);
        }

        void ringerStopFromPhone(String id) {
            if (ringer.stopFromPhone(id)) ringerStop();
        }

        /** The user presses a button of the owner on screen; a phone ring may take over before it is handled. */
        void ringerUserAction(int g, boolean snooze) {
            if (ringerGen != g || !ringerOn) return;
            final RingerOwner.Owner shown = ringerShown;
            final int deathsAtPress = deaths;
            long delay = forcedPressDelay >= 0 ? forcedPressDelay : chance(0.9) ? 0 : rand(10, 2 * S);
            forcedPressDelay = -1;
            if (delay == 0) ringerActionArrives(g, shown, snooze);
            else at(now + delay, () -> { if (deaths == deathsAtPress) ringerActionArrives(g, shown, snooze); });
        }

        void ringerActionArrives(int g, RingerOwner.Owner shown, boolean snooze) {
            if (ringerGen != g) return; // that ringing is over
            RingerOwner.Owner o = ringer.userAction(shown.number);
            if (o == null) violation("the ringer lost an action");
            else if (o.phone != shown.phone || o.phone && (!o.id.equals(shown.id) || o.ring != shown.ring)) {
                violation("an action on the ringer reached another ring");
            }
            if (o == null) return;
            if (!ringer.ringing()) ringerStop();
            else {
                // Another ring took over meanwhile and keeps sounding: the user answers it too.
                at(now + 10 * S, () -> ringerUserAction(g, true));
            }
            if (o.phone && o.id != null) sendToPhone(() -> phoneAction(o.id, o.ring, o.ring, snooze));
            else if (snooze) watchSnooze(o.number, ringerSince.get(o.number));
        }

        // ---- device events

        void reboot(long offFor) {
            rec(K.OFF, 0);
            deviceOn = false;
            alive = false;
            linkDown();
            ringerStop();
            armed.clear();
            owner = new ForkOwner();
            deaths++;
            screenKind = 0;
            shown.acted();
            at(now + offFor, () -> {
                deviceOn = true;
                alive = true;
                rec(K.BOOT, 0);
                watchRearm();
                at(now + rand(S, 30 * S), this::linkUp);
            });
        }

        void refuseFor(long dur) {
            refusing = true;
            at(now + dur, () -> {
                refusing = false;
                if (deviceOn) {
                    ensureProcess();
                    watchRearm(); // the exact-alarm permission broadcast
                }
            });
        }
    }

    /** AlarmRinger's limit (watch-only class; the value is mirrored here). */
    static final class AlarmRingerTimeout {
        static final long MAX_RING_MS = 10 * MIN;
    }

    // ------------------------------------------------------------------ reference model

    /**
     * Decides from the records alone what had to ring. Rules (docs/alarm-state-machine.md):
     * an occurrence is pending from its creation (a live phone time received, or a snooze, which
     * rings 10 min after the user's action) until it is handled, superseded (phone: a different
     * phone time received; snooze: a newer snooze), or dropped by a re-arm after boot when its
     * fire is 10 min overdue. A delivered fire names its occurrence by its fire time; it is handled
     * only if that occurrence is pending and its fire time (less 1 s) was reached. A handled
     * occurrence rings unless a ring was already sounding on the watch or the phone's ring for it
     * arrived (from 1 min before it). If the fork could not start its alert, it rings within
     * {@link #FAIL_REPORT}, unless a phone ring or another of the watch's rings sounds by then or the
     * bridge dies. Every pending occurrence must be handled within the delivery
     * time of its fire unless a crash, a refused arming or a reboot came in between.
     */
    static final class Model {
        /** A start that is on its way, and the report if it fails, take less than this. */
        static final long FAIL_REPORT = 700;

        static final class Occ {
            final long at;
            final boolean snooze;
            final long createdAt;
            long endedAt = Long.MAX_VALUE;
            boolean handled;
            long handledAt;

            Occ(long at, boolean snooze, long createdAt) {
                this.at = at;
                this.snooze = snooze;
                this.createdAt = createdAt;
            }

            long fire() { return at + G; }
        }

        final List<String> errors = new ArrayList<>();
        final List<Occ> all = new ArrayList<>();
        Occ phone, snooze;
        boolean ringer;
        long lastRingIn = Long.MIN_VALUE;
        final List<Long> crashes = new ArrayList<>(), refusals = new ArrayList<>(), boots = new ArrayList<>(), offs = new ArrayList<>();

        boolean pending(Occ o) { return o != null && !o.handled && o.endedAt == Long.MAX_VALUE; }

        void check(List<Rec> trace, long end) {
            for (int i = 0; i < trace.size(); i++) {
                Rec r = trace.get(i);
                switch (r.k) {
                    case NEXT: {
                        if (pending(phone) && phone.at == r.v) break; // unchanged
                        if (phone != null && phone.endedAt == Long.MAX_VALUE && !phone.handled) phone.endedAt = r.at;
                        phone = null;
                        if (r.v > 0 && r.v + G > r.at) {
                            phone = new Occ(r.v, false, r.at);
                            all.add(phone);
                        }
                        break;
                    }
                    case SNOOZE: {
                        if (pending(snooze)) snooze.endedAt = r.at;
                        snooze = new Occ(r.at + AlarmCore.SNOOZE_MS - G, true, r.at);
                        all.add(snooze);
                        break;
                    }
                    case RING_IN: lastRingIn = r.at; break;
                    case RINGER_ON: ringer = true; break;
                    case RINGER_OFF: ringer = false; break;
                    case CRASH: if (r.v == 1) crashes.add(r.at); break;
                    case REFUSED_ARM: refusals.add(r.at); break;
                    case OFF: offs.add(r.at); break;
                    case BOOT: {
                        boots.add(r.at);
                        for (Occ o : new Occ[]{phone, snooze}) {
                            if (pending(o) && r.at - o.fire() >= AlarmSlot.STALE_MS) o.endedAt = r.at;
                        }
                        break;
                    }
                    case RECEIVER: {
                        long o = r.v - G;
                        boolean live = r.at >= r.v - AlarmSlot.EARLY_FIRE_MS;
                        boolean p = live && pending(phone) && phone.at == o;
                        boolean sn = live && pending(snooze) && snooze.at == o;
                        boolean rang = false, crashed = false, later = false;
                        for (int j = i + 1; j < trace.size() && trace.get(j).at == r.at && trace.get(j).k != K.RECEIVER; j++) {
                            if (trace.get(j).k == K.LOCAL_RING && trace.get(j).v == r.v) rang = true;
                            if (trace.get(j).k == K.CRASH && trace.get(j).v == 1) crashed = true;
                            if ((trace.get(j).k == K.START_FAILED || trace.get(j).k == K.START_SENT) && trace.get(j).v == r.v) later = true;
                        }
                        for (int j = i + 1; later && j < trace.size() && trace.get(j).at <= r.at + FAIL_REPORT; j++) {
                            K k = trace.get(j).k;
                            if (k == K.LOCAL_RING || k == K.RING_IN) rang = true;
                            if (k == K.CRASH || k == K.OFF) crashed = true;
                        }
                        if (!p && !sn) {
                            if (rang) errors.add("ring for " + (o - T0) + " at " + (r.at - T0) + " that was not pending or not due");
                            break;
                        }
                        if (p) { phone.handled = true; phone.handledAt = r.at; }
                        if (sn) { snooze.handled = true; snooze.handledAt = r.at; }
                        boolean suppressed = ringer || lastRingIn >= o - AlarmCore.RING_MATCH_BEFORE_MS;
                        if (suppressed && rang) errors.add("ring for " + (o - T0) + " although covered");
                        if (!suppressed && !rang && !crashed) errors.add("no ring for due " + (o - T0) + " at " + (r.at - T0));
                        break;
                    }
                    default: break;
                }
            }
            // Liveness: every occurrence still pending at its due time was handled by then. A reboot
            // while it is pending moves the due time to just after the boot (or drops it, above).
            for (Occ o : all) {
                long due = o.fire() + MAX_DELIVERY + 300;
                for (int k = 0; k < boots.size(); k++) {
                    // Off (or booting) at its due time: it is due again just after the boot.
                    long off = offs.get(k), b = boots.get(k);
                    if (b >= o.createdAt && off <= due) due = Math.max(due, b + MAX_DELIVERY + 300);
                }
                if (due > end || (o.handled && o.handledAt <= due) || o.endedAt < due) continue;
                if (excused(o, due)) continue;
                errors.add((o.snooze ? "snooze " : "phone ") + (o.at - T0) + (o.handled ? " handled late, at " + (o.handledAt - T0) : " never handled"));
            }
        }

        /** A crash at a commit point or a refused arming between its creation and its due time. */
        boolean excused(Occ o, long due) {
            for (long c : crashes) if (c >= o.createdAt && c <= due) return true;
            for (long c : refusals) if (c >= o.createdAt && c <= due) return true;
            return false;
        }
    }

    // ------------------------------------------------------------------ random runs

    static Sim randomRun(long seed, boolean fork, boolean xiaomi, long horizon) {
        Sim sim = new Sim(seed, fork, xiaomi);
        Random r = sim.rnd;
        sim.disk.slots = true;
        sim.linkUp();
        // The user sets and changes alarms, the link drops and comes back, the watch dies or reboots.
        long t = T0;
        while (t < T0 + horizon) {
            t += sim.rand(30 * S, 25 * MIN);
            if (t >= T0 + horizon) break;
            final double what = r.nextDouble();
            final long at = t;
            if (what < 0.35) {
                long ring = at + sim.rand(2 * MIN, 40 * MIN);
                sim.at(at, () -> sim.setTruth(ring));
            } else if (what < 0.42) {
                sim.at(at, () -> sim.setTruth(0));
            } else if (what < 0.62) {
                long down = sim.rand(5 * S, 20 * MIN);
                sim.at(at, sim::linkDown);
                sim.at(at + down, sim::linkUp);
            } else if (what < 0.70) {
                sim.at(at, () -> { if (sim.alive && sim.deviceOn) sim.die(0); });
            } else if (what < 0.74) {
                sim.at(at, () -> { if (sim.deviceOn) sim.reboot(sim.rand(20 * S, 20 * MIN)); });
            } else if (what < 0.78) {
                sim.at(at, () -> { if (sim.deviceOn) sim.refuseFor(sim.rand(10 * S, 10 * MIN)); });
            } else {
                // A duplicate hello (the watch reconnects inside the same session).
                sim.at(at, () -> { if (sim.up) sim.at(sim.now + 100, () -> sim.phoneRead(false)); });
            }
        }
        if (xiaomi) {
            // HyperOS sets an alarm clock of its own about 5 min ahead when the screen locks.
            Random o = new Random(~seed);
            for (long at = T0; at < T0 + horizon; at += (long) (o.nextDouble() * 30 * MIN)) {
                final long ahead = (long) (o.nextDouble() * 8 * MIN);
                sim.at(at, () -> sim.otherAlarm(sim.now + ahead));
            }
        }
        sim.runUntil(T0 + horizon);
        return sim;
    }

    /** Quiet tail: link up, no changes. The watch must then hold the phone's live next ring. */
    static void settle(Sim sim) {
        sim.pRefuseSend = 0;
        sim.pCrash = 0;
        if (!sim.deviceOn) sim.runUntil(sim.now + 25 * MIN);
        sim.alive = true;
        sim.refusing = false;
        // A refused send is retried by the next read or hello: reconnect once, then wait until the
        // phone has been quiet for 30 s (its own ring moves its next alarm on).
        sim.linkDown();
        sim.linkUp();
        for (int i = 0; i < 40 && (i == 0 || sim.now - sim.truthChangedAt < 30 * S); i++) sim.runUntil(sim.now + 30 * S);
    }

    static String around(Sim sim, long at, long span) {
        StringBuilder b = new StringBuilder();
        for (Rec r : sim.trace) if (Math.abs(r.at - at) <= span) b.append(r).append(' ');
        return b.toString();
    }

    static void verify(Sim sim, String what) {
        Model m = new Model();
        m.check(sim.trace, sim.now);
        List<String> all = new ArrayList<>(sim.violations);
        all.addAll(m.errors);
        if (!all.isEmpty()) {
            throw new AssertionError(what + ": " + all.size() + " problem(s), first: " + all.get(0)
                    + (TestKit.VERBOSE ? "\n" + sim.trace : ""));
        }
    }

    static void randomRuns(boolean fork, boolean xiaomi, int runs) {
        int rings = 0, receivers = 0;
        for (int i = 0; i < runs; i++) {
            long seed = 1000L * (fork ? 2 : 1) + (xiaomi ? 500_000L : 0) + i;
            Sim sim = randomRun(seed, fork, xiaomi, 8 * H);
            settle(sim);
            verify(sim, "seed " + seed);
            long expect = sim.truth > 0 && sim.truth + G > sim.now ? sim.truth : 0;
            eq(expect, sim.disk.t, "seed " + seed + ": the watch holds the phone's next ring");
            for (Rec r : sim.trace) {
                if (r.k == K.LOCAL_RING) rings++;
                if (r.k == K.RECEIVER) receivers++;
            }
        }
        check(rings > runs / 2, "the runs exercised local rings (" + rings + ")");
        check(receivers > runs, "the runs exercised fires (" + receivers + ")");
    }

    // ------------------------------------------------------------------ scripted sequences

    static Sim quiet(boolean fork) {
        Sim sim = new Sim(7, fork, false);
        sim.pRefuseSend = 0;
        sim.pCrash = 0;
        sim.pDup = 0;
        sim.pUpdatedExtras = 0;
        sim.pStartFail = 0;
        sim.autoUser = false;
        sim.disk.slots = true;
        sim.linkUp();
        sim.runUntil(T0 + S);
        return sim;
    }

    static void snoozeSurvivesPhoneUpdates() {
        Sim sim = quiet(false);
        // The phone's alarm at +5 min; the link is down when it rings, so only the watch rings it.
        sim.setTruth(T0 + 5 * MIN);
        sim.runUntil(T0 + 4 * MIN);
        sim.linkDown();
        sim.runUntil(T0 + 5 * MIN + G + MAX_DELIVERY);
        check(sim.ringerOn, "the fallback rings");
        sim.ringerUserAction(sim.ringerGen, true); // snooze on the watch
        long snoozeAt = sim.disk.snooze;
        check(snoozeAt > 0, "watch snooze saved");
        // The link comes back (the hello sends the phone's advanced alarm), and the phone moves it again.
        sim.linkUp();
        sim.runUntil(sim.now + 20 * S);
        sim.setTruth(T0 + 4 * H);
        sim.runUntil(sim.now + 20 * S);
        sim.linkDown();
        sim.linkUp();
        sim.runUntil(snoozeAt + G + MAX_DELIVERY + S);
        eq(0L, sim.disk.snooze, "snooze consumed");
        check(sim.ringerOn, "the snooze rang");
        eq(T0 + 4 * H, sim.disk.t, "the phone's alarm kept alongside");
        verify(sim, "snooze survives phone updates");
    }

    static void replacedBeforeDeliveryDoesNotRing() {
        Sim sim = quiet(false);
        sim.watchNext(T0 + MIN);
        // The fire is dispatched, but the phone's replacement arrives before the receiver runs.
        sim.runUntil(T0 + MIN + G - 1);
        sim.receiverDelayOverride(T0 + MIN + G + 3 * S);
        sim.runUntil(T0 + MIN + G + S);
        sim.watchNext(T0 + 2 * H);
        sim.runUntil(T0 + MIN + G + 5 * S);
        check(!sim.ringerOn, "no ring for the replaced time");
        eq(T0 + 2 * H, sim.disk.t, "the replacement is kept");
        check(sim.armed.containsKey(RC_PHONE), "the replacement is armed");
        verify(sim, "replaced before delivery");
    }

    static void refusedArmingRecoversOnPermission() {
        Sim sim = quiet(false);
        sim.refusing = true;
        sim.watchNext(T0 + 10 * MIN);
        check(!sim.armed.containsKey(RC_PHONE), "refused");
        sim.refuseFor(2 * MIN); // the permission comes back at +2 min: re-arm
        sim.runUntil(T0 + 3 * MIN);
        check(sim.armed.containsKey(RC_PHONE), "armed after the permission broadcast");
        sim.pRingFrameLost = 1;
        sim.runUntil(T0 + 10 * MIN + G + MAX_DELIVERY);
        check(sim.ringerOn, "rang");
    }

    static void rebootDropsOnlyStale() {
        for (long off : new long[]{5 * MIN, 25 * MIN}) {
            Sim sim = quiet(false);
            sim.truth = T0 + 10 * MIN; // the hello after the boot sends the same time
            sim.watchNext(T0 + 10 * MIN);
            sim.runUntil(T0 + 8 * MIN);
            sim.reboot(off);
            sim.runUntil(T0 + 8 * MIN + off + MAX_DELIVERY + S);
            boolean rang = false;
            for (Rec r : sim.trace) if (r.k == K.LOCAL_RING) rang = true;
            eq(off < 12 * MIN, rang, "reboot " + off / MIN + " min: rings late only within 10 min");
            verify(sim, "reboot " + off / MIN + " min");
        }
    }

    static void duplicateAndEarlyFiresDropped() {
        Sim sim = quiet(false);
        sim.watchNext(T0 + 5 * MIN);
        sim.watchSnooze(); // snooze at +10 min - 5 s: both slots armed
        long early = AlarmSlot.fireAt(sim.disk.snooze);
        sim.receiver(early); // delivered with the newer arming's extras, before its time
        check(!sim.ringerOn, "early fire dropped");
        sim.runUntil(T0 + 5 * MIN + G + MAX_DELIVERY);
        sim.receiver(AlarmSlot.fireAt(T0 + 5 * MIN)); // second delivery
        int rings = 0;
        for (Rec r : sim.trace) if (r.k == K.LOCAL_RING) rings++;
        eq(1, rings, "one ring for the phone time");
        verify(sim, "duplicate and early fires");
    }

    static void legacyCopySettled() {
        for (boolean same : new boolean[]{true, false}) {
            Sim sim = quiet(false);
            // State of watch bridge 1.18: one slot, holding a time 4 min ahead.
            sim.disk = new AlarmCore.State();
            sim.disk.t = T0 + 4 * MIN;
            sim.watchRearm(); // MY_PACKAGE_REPLACED
            eq(T0 + 4 * MIN, sim.disk.snooze, "copied as a possible snooze");
            sim.watchNext(same ? T0 + 4 * MIN : T0 + DAY); // the reconnect hello's alarm/next
            eq(same ? 0L : T0 + 4 * MIN, sim.disk.snooze, same ? "it was the phone's alarm" : "kept as a snooze");
            if (same) sim.watchNext(0); // the phone alarm is then cancelled
            sim.pRingFrameLost = 1;
            sim.runUntil(T0 + 4 * MIN + G + MAX_DELIVERY);
            eq(!same, sim.ringerOn, same ? "a cancelled phone alarm does not ring" : "the snooze rings");
        }
    }

    static void forkKeepsOwnersApart() {
        Sim sim = quiet(true);
        // A phone alert is on screen when a watch snooze falls due: AlarmRinger rings the snooze.
        sim.watchSnooze();
        long due = AlarmSlot.fireAt(sim.disk.snooze);
        sim.runUntil(due - 2 * MIN);
        sim.forkShowAt(2, "p1", sim.now);
        sim.runUntil(due + MAX_DELIVERY);
        check(sim.ringerOn, "AlarmRinger rings the snooze");
        eq(2, sim.screenKind, "the phone alert stays on screen");
        // The phone stops p1: the fork stops, AlarmRinger keeps the snooze ringing.
        sim.watchPhoneStop("p1");
        sim.runUntil(sim.now + 3 * S);
        eq(0, sim.screenKind, "fork stopped");
        check(sim.ringerOn, "snooze still ringing");
        // Then the watch's own ring on the fork, and a late stop for p1: the ring stays.
        sim.ringerStop();
        sim.runUntil(sim.now + 3 * S);
        sim.localRing();
        eq(1, sim.screenKind, "local ring on the fork");
        sim.watchPhoneStop("p1");
        sim.runUntil(sim.now + 3 * S);
        eq(1, sim.screenKind, "a late phone stop leaves the watch's own ring");
        check(sim.violations.isEmpty(), "no ownership violation: " + sim.violations);
    }

    static void forkDelayedStopNotOnNewerAlert() {
        Sim sim = quiet(true);
        sim.forkShowAt(2, "p1", sim.now);
        sim.runUntil(sim.now + 500);
        sim.watchPhoneStop("p1"); // applied by the fork 1.5 s from now
        sim.runUntil(sim.now + 500);
        sim.localRing(); // within the settle time: must not use the fork
        check(sim.ringerOn, "AlarmRinger rings instead");
        sim.runUntil(sim.now + 3 * S);
        check(sim.violations.isEmpty(), "no ownership violation: " + sim.violations);
    }

    static void forkLateActionKeepsItsAlert() {
        // The watch's own ring is on the fork; the user snoozes it, and a phone ring takes the fork
        // before the action's broadcast reaches the bridge.
        Sim sim = quiet(true);
        sim.localRing();
        eq(1, sim.screenKind, "local ring on the fork");
        int local = sim.screenGen;
        sim.forcedActionDelay = 2 * S;
        sim.forkUserAction(local, true);
        sim.runUntil(sim.now + S);
        sim.watchPhoneRing("p1");
        eq(2, sim.screenKind, "p1 on the fork");
        int p1 = sim.screenGen;
        sim.runUntil(sim.now + 2 * S);
        check(sim.disk.snooze > 0, "the late Snooze snoozes the watch's own ring");
        // The phone alert p1 still owns the fork: its Dismiss goes to p1, and so does a late one
        // that p2 overtakes.
        eq(ForkOwner.Kind.PHONE, sim.owner.kind(), "p1 keeps the fork");
        sim.forcedActionDelay = 2 * S;
        sim.forkUserAction(p1, false);
        sim.runUntil(sim.now + S);
        sim.watchPhoneRing("p2");
        sim.runUntil(sim.now + 2 * S);
        eq("p2", sim.owner.phoneId(), "p2 keeps the fork");
        check(sim.violations.isEmpty(), "every action reaches the alert it was taken on: " + sim.violations);
        // An action naming an alert this process never sent is ignored; an older fork names none,
        // and its action goes to the current alert.
        eq(ForkOwner.Route.NONE, sim.owner.userAction(false, 1).route, "unknown alert ignored");
        eq("p2", sim.owner.phoneId(), "and p2 keeps the fork");
        ForkOwner.Action a = sim.owner.userAction(true, 0);
        check(a.route == ForkOwner.Route.PHONE && "p2".equals(a.id), "an older fork's action goes to the current alert");
    }

    static void forkLateActionAfterReplayOrStop() {
        Sim sim = quiet(true);
        // The phone replays a live ring twice (state syncs) while the user's Dismiss is on its way:
        // the replays keep the alert's name, so the Dismiss still reaches p1.
        sim.watchPhoneRing("p1");
        sim.forcedActionDelay = 3 * S;
        sim.forkUserAction(sim.screenGen, false);
        sim.runUntil(sim.now + 500);
        sim.watchPhoneRing("p1");
        sim.runUntil(sim.now + 500);
        sim.watchPhoneRing("p1");
        sim.runUntil(sim.now + 3 * S);
        check(sim.violations.isEmpty(), "the replayed ring's action reaches p1: " + sim.violations);
        sim.watchPhoneStop("p1");
        sim.runUntil(sim.now + 5 * S);
        // The phone ends p2's ring and the watch's own ring takes the fork before p2's Snooze arrives:
        // the Snooze is not sent, since a later ring could reuse p2's id on the phone.
        sim.watchPhoneRing("p2");
        sim.forcedActionDelay = 3 * S;
        sim.forkUserAction(sim.screenGen, true);
        sim.runUntil(sim.now + 200);
        sim.watchPhoneStop("p2");
        sim.runUntil(sim.now + 2600);
        sim.localRing();
        eq(1, sim.screenKind, "the watch's own ring on the fork");
        sim.runUntil(sim.now + S);
        eq(ForkOwner.Kind.LOCAL, sim.owner.kind(), "the watch's ring keeps the fork");
        check(sim.violations.isEmpty(), "no action for an ended ring: " + sim.violations);
        // A start that fails changes nothing: the owner changes only in rang().
        long name = sim.owner.nextAlert("p3", 0, sim.now);
        check(name > 0, "a name is offered");
        eq(ForkOwner.Kind.LOCAL, sim.owner.kind(), "a failed start leaves the owner");
    }

    static void forkLocalRingsHaveTheirOwnNames() {
        // Both of the watch's occurrences ring in the fork; the first one's Dismiss arrives after
        // the second ring started, and the user then snoozes the second.
        Sim sim = quiet(true);
        sim.localRing();
        sim.forcedActionDelay = 2 * S;
        sim.forkUserAction(sim.screenGen, false);
        sim.runUntil(sim.now + S);
        sim.localRing();
        sim.runUntil(sim.now + 2 * S);
        sim.forcedActionDelay = 10;
        sim.forkUserAction(sim.screenGen, true);
        sim.runUntil(sim.now + S);
        check(sim.violations.isEmpty(), "each local ring keeps its action: " + sim.violations);
        check(sim.disk.snooze > 0, "the second ring is snoozed");
    }

    static void forkFailedStartGivesTheAlertBack() {
        // p1 is on screen. p2's start is handed over but fails inside the fork. p1's stop, before or
        // after the fork's report, still ends p1's alert.
        for (long wait : new long[]{0, S}) {
            Sim sim = quiet(true);
            sim.watchPhoneRing("p1");
            sim.runUntil(sim.now + 5 * S);
            sim.failNextStart = true;
            sim.watchPhoneRing("p2");
            sim.runUntil(sim.now + wait);
            sim.watchPhoneStop("p1");
            sim.runUntil(sim.now + 5 * S);
            check(sim.violations.isEmpty(), "stop " + wait + " ms after the failed start: " + sim.violations);
            eq(0, sim.screenKind, "p1's alert ended");
        }
        // The watch's own ring stays the owner too: its Snooze is not lost. AlarmRinger rings p1
        // until its stop.
        Sim sim = quiet(true);
        sim.localRing();
        sim.failNextStart = true;
        sim.watchPhoneRing("p1");
        sim.runUntil(sim.now + S);
        check(sim.ringerOn, "AlarmRinger rings p1 instead");
        sim.watchPhoneStop("p1");
        sim.runUntil(sim.now + 5 * S);
        check(!sim.ringerOn, "until p1's stop");
        eq(1, sim.screenKind, "p1's stop leaves the watch's own ring");
        sim.forkUserAction(sim.screenGen, true);
        sim.runUntil(sim.now + 5 * S);
        check(sim.disk.snooze > 0, "the watch's own ring is snoozed");
        check(sim.violations.isEmpty(), "no ownership violation: " + sim.violations);
    }

    static void failedStartStoppedByThePhoneStaysSilent() {
        // The phone stops p1 before the fork's report of its failed start arrives: p1 is over.
        Sim sim = quiet(true);
        sim.failNextStart = true;
        sim.forcedReportDelay = S;
        sim.watchPhoneRing("p1");
        sim.runUntil(sim.now + 200);
        sim.watchPhoneStop("p1");
        sim.runUntil(sim.now + 5 * S);
        check(!sim.ringerOn, "nothing rings after p1's stop");
        check(sim.violations.isEmpty(), "no violation: " + sim.violations);
    }

    static void lateForkStopKeepsANewerAlert() {
        // p1's stop reaches the fork 4 s late: the watch's own ring has taken the fork by then.
        Sim sim = quiet(true);
        sim.watchPhoneRing("p1");
        sim.runUntil(sim.now + 5 * S);
        sim.forcedStopDelay = 4 * S;
        sim.watchPhoneStop("p1");
        sim.runUntil(sim.now + 3 * S);
        sim.localRing();
        eq(1, sim.screenKind, "the watch's own ring took the fork");
        sim.runUntil(sim.now + 5 * S);
        eq(1, sim.screenKind, "p1's late stop leaves it ringing");
        check(sim.violations.isEmpty(), "no violation: " + sim.violations);
        // A stop that overtakes its start: the start does not ring. An older bridge names nothing.
        ShownAlert s = new ShownAlert();
        s.started(1, 10);
        check(!s.stop(2, 20), "a stop for an alert not seen yet leaves the one showing");
        check(!s.mayStart(2, 20) && s.mayStart(2, 30) && s.mayStart(1, 20), "and that start does not ring");
        check(s.skipped(2) && !s.skipped(1), "the bridge hears of it, since the other alert still shows");
        check(!s.failed(1, 11) && s.stop(1, 11), "a failed replay leaves its alert to the replay's stop");
        s.started(1, 40);
        check(s.stop(1, 50) && !s.mayStart(1, 50) && !s.mayStart(1, 45), "a stop that overtakes a replay ends the alert, and the replay stays silent");
        check(!s.skipped(1), "nothing shows, so there is no alert to give back");
        s.started(3, 60);
        s.started(3, 70);
        check(!s.stop(3, 60), "a pause's late stop leaves the alert the bridge started again");
        check(s.mayStart(1, 0) && s.stop(0, 0), "an unnamed stop ends whatever shows");
    }

    static void actionStaysWithItsRingOfAReusedId() {
        // The Clock reuses the id for its next ring. The action on the first ring crosses its stop on
        // the link, and reaches the phone when the next ring is live.
        Sim sim = quiet(true);
        sim.phoneRingId = "clock";
        sim.phoneRing = 100;
        sim.watchPhoneRing("clock", 100);
        sim.forcedActionDelay = 10;
        sim.forkUserAction(sim.screenGen, false);
        sim.runUntil(sim.now + 11);
        sim.phoneRing = 200;
        sim.runUntil(sim.now + 2 * S);
        eq("clock", sim.phoneRingId, "the next ring still rings");
        // Its stop was lost with the link: the next ring is another alert, with its own action.
        sim.watchPhoneRing("clock", 200);
        ForkOwner.Action a = sim.owner.userAction(false, sim.shown.alert());
        check(a.route == ForkOwner.Route.PHONE && a.ring == 200, "the action names the next ring");
        check(sim.violations.isEmpty(), "no violation: " + sim.violations);
    }

    static void syncOfTwoLiveRingsKeepsTheirNames() {
        // Two Clock rings are live; the user acts on the one showing while a sync replays both.
        Sim sim = quiet(true);
        sim.watchPhoneRing("a", 1);
        sim.watchPhoneRing("b", 2);
        sim.forcedActionDelay = 2 * S;
        sim.forkUserAction(sim.screenGen, false);
        for (int i = 0; i < 2; i++) {
            sim.runUntil(sim.now + 300);
            sim.watchPhoneRing("a", 1);
            sim.watchPhoneRing("b", 2);
        }
        sim.runUntil(sim.now + 3 * S);
        check(sim.violations.isEmpty(), "b's action still reaches b: " + sim.violations);
    }

    static void overlappingFailedStartsGiveTheAlertBack() {
        // A is showing; p1 and p2 are handed over before either failure is reported. Both fail, in
        // either order: A is still the current alert.
        for (boolean phone : new boolean[]{false, true}) {
            for (boolean firstReportFirst : new boolean[]{true, false}) {
                Sim sim = quiet(true);
                if (phone) sim.watchPhoneRing("a", 1);
                else sim.localRing();
                int shown = sim.screenGen;
                sim.runUntil(sim.now + 5 * S);
                sim.failNextStart = true;
                sim.forcedReportDelay = firstReportFirst ? 500 : 900;
                sim.watchPhoneRing("p1", 2);
                sim.failNextStart = true;
                sim.forcedReportDelay = 700;
                sim.watchPhoneRing("p2", 3);
                if (phone) {
                    sim.watchPhoneStop("a", 1); // not sent while p2 is taken for the current alert
                    sim.runUntil(sim.now + 5 * S);
                    eq(0, sim.screenKind, "a's stop ends its alert");
                } else {
                    sim.runUntil(sim.now + 2 * S);
                    sim.forkUserAction(shown, true);
                    sim.runUntil(sim.now + 5 * S);
                    check(sim.disk.snooze > 0, "the watch's own ring is snoozed");
                }
                check(sim.ringerOn, "AlarmRinger rings the last one");
                eq("p2", sim.ringer.current().id, "in either order of the reports");
                sim.watchPhoneStop("p1", 2);
                check(sim.ringerOn, "the earlier one's stop leaves it ringing");
                sim.watchPhoneStop("p2", 3);
                check(!sim.ringerOn, "its own stop ends it");
                check(sim.violations.isEmpty(), "no violation: " + sim.violations);
            }
        }
    }

    static void refusedStartKeepsTheStopTarget() {
        // The bridge restarts while the fork shows p1. Then a start of p1 is refused by Android, or fails
        // inside the fork: p1's stop still ends the alert this process does not know.
        for (boolean refused : new boolean[]{true, false}) {
            Sim sim = quiet(true);
            sim.watchPhoneRing("p1", 1);
            sim.runUntil(sim.now + 5 * S);
            sim.owner = new ForkOwner();
            sim.screenAliveAcrossCrash = true;
            if (refused) {
                sim.owner.nextStart(sim.now);
            } else {
                sim.failNextStart = true;
                sim.watchPhoneRing("p2", 2);
                sim.runUntil(sim.now + S);
            }
            sim.watchPhoneStop("p1", 1);
            sim.runUntil(sim.now + 5 * S);
            eq(0, sim.screenKind, "p1's stop ends its alert, refused=" + refused);
        }
    }

    static void stopBeforeItsStartGivesTheAlertBack() {
        // p1 is on screen. p2's stop reaches the fork before p2's start, which then does not ring: p1
        // still shows, and its own stop, before or after, ends it.
        for (long wait : new long[]{0, 5 * S}) {
            Sim sim = quiet(true);
            sim.watchPhoneRing("p1");
            sim.runUntil(sim.now + 5 * S);
            sim.forcedStartDelay = 500;
            sim.watchPhoneRing("p2");
            sim.runUntil(sim.now + 50);
            sim.watchPhoneStop("p2");
            sim.runUntil(sim.now + 50 + wait);
            eq("p1", sim.screenId, "p1 stays on screen");
            sim.watchPhoneStop("p1");
            sim.runUntil(sim.now + 15 * S);
            eq(0, sim.screenKind, "p1's stop ends its alert, wait " + wait);
            check(!sim.ringerOn, "p2 is over: nothing rings it");
            check(sim.violations.isEmpty(), "no violation: " + sim.violations);
        }
    }

    static void stopOvertakesSeveralReplays() {
        // Two replays of p1 are on their way when its stop arrives: neither rings.
        Sim sim = quiet(true);
        sim.watchPhoneRing("p1", 1);
        sim.runUntil(sim.now + 5 * S);
        for (int i = 0; i < 2; i++) {
            sim.forcedStartDelay = 500;
            sim.watchPhoneRing("p1", 1);
            sim.runUntil(sim.now + 10);
        }
        sim.watchPhoneStop("p1", 1);
        sim.runUntil(sim.now + 15 * S);
        eq(0, sim.screenKind, "p1 stays silent after its stop");
        check(sim.violations.isEmpty(), "no violation: " + sim.violations);
    }

    static void failedReplayAfterTheSnoozeStaysSilent() {
        // p1's replay is on its way when the user snoozes p1, then fails: the Snooze was handled.
        Sim sim = quiet(true);
        sim.watchPhoneRing("p1", 1);
        sim.runUntil(sim.now + 5 * S);
        sim.forcedStartDelay = 500;
        sim.failNextStart = true;
        sim.watchPhoneRing("p1", 1);
        sim.forcedActionDelay = 50;
        sim.forkUserAction(sim.screenGen, true);
        sim.runUntil(sim.now + 5 * S);
        check(!sim.ringerOn, "the snoozed ring does not ring again");
        check(sim.violations.isEmpty(), "no violation: " + sim.violations);
    }

    static void handledActionRetiresWhatItsAlertReplaced() {
        // a shows, b replaces it, c's start fails in the fork. The user dismisses b before the bridge
        // hears of c's failure: nothing shows then, so a does not come back.
        Sim sim = quiet(true);
        sim.watchPhoneRing("a", 1);
        sim.runUntil(sim.now + 5 * S);
        sim.watchPhoneRing("b", 2);
        sim.runUntil(sim.now + 5 * S);
        int b = sim.screenGen;
        sim.failNextStart = true;
        sim.forcedReportDelay = S;
        sim.watchPhoneRing("c", 3);
        sim.forcedActionDelay = 100;
        sim.forkUserAction(b, false);
        sim.runUntil(sim.now + 5 * S);
        eq(ForkOwner.Kind.NONE, sim.owner.kind(), "no owner is left");
        // With c still on its way when b is dismissed and d failing, c is the one that shows.
        ForkOwner o = new ForkOwner();
        long first = o.rang("b", 1, T0);
        o.rang("c", 2, T0 + 10);
        o.rang("d", 3, T0 + 20);
        o.userAction(false, first);
        o.startFailed(o.start(), T0 + 30);
        eq("c", o.phoneId(), "a newer alert stays eligible");
        check(sim.owner.freeForLocal(sim.now), "the fork is free");
        check(sim.violations.isEmpty(), "no violation: " + sim.violations);
    }

    static void lateOlderStartKeepsTheNewerAlert() {
        // Both starts are on their way (the fork's process is starting) and the older one arrives last.
        Sim sim = quiet(true);
        sim.forcedStartDelay = 500;
        sim.watchPhoneRing("p1", 1);
        sim.watchPhoneRing("p2", 2);
        sim.runUntil(sim.now + 5 * S);
        eq("p2", sim.screenId, "the newer alert stays on screen");
        sim.watchPhoneStop("p1", 1);
        sim.watchPhoneStop("p2", 2);
        sim.runUntil(sim.now + 15 * S);
        eq(0, sim.screenKind, "nothing rings after both stops");
        ShownAlert s = new ShownAlert();
        s.started(1, T0);
        check(!s.mayStart(2, T0 - S) && s.mayStart(2, T0 - H), "a much older name means that the clock went back");
        check(sim.violations.isEmpty(), "no violation: " + sim.violations);
    }

    static void olderSnoozeKeepsTheRingersNewer() {
        // The Snooze of the watch's own ring in the fork is still on its way when AlarmRinger rings the
        // next one and the user snoozes that.
        Sim sim = quiet(true);
        sim.localRing();
        sim.runUntil(sim.now + S);
        sim.forcedActionDelay = 5 * S;
        sim.forkUserAction(sim.screenGen, true);
        sim.runUntil(sim.now + S);
        sim.ringerStart(false, null, 0);
        sim.runUntil(sim.now + S);
        sim.forcedPressDelay = 0;
        sim.ringerUserAction(sim.ringerGen, true);
        sim.runUntil(sim.now + S);
        long newer = sim.disk.snooze;
        check(newer > 0, "the newer ring is snoozed");
        sim.runUntil(sim.now + 5 * S);
        eq(newer, sim.disk.snooze, "the older Snooze does not move it");
        check(sim.violations.isEmpty(), "no violation: " + sim.violations);
    }

    static void snoozeAfterTheClockWentBack() {
        // The clock was set back an hour after a Snooze: the next ring's name is lower, but it is newer.
        AlarmCore.State s = new AlarmCore.State();
        s.slots = true;
        check(AlarmCore.snooze(s, T0, T0), "snoozed");
        check(AlarmCore.snooze(s, T0 - H, T0 - H), "the next Snooze counts");
        eq(T0 - H + AlarmCore.SNOOZE_MS - G, s.snooze, "from the new time");
        check(!AlarmCore.snooze(s, T0 - 2 * H, T0 - H), "an older ring's does not");
        s.snooze = 0;
        check(AlarmCore.snooze(s, T0 - 2 * H, T0 - H), "unless the newer snooze already rang");
    }

    static void downgradeAndBackKeepsTheSnooze() {
        // 1.19 left a snooze, overdue or not; 1.18 then saved its own, newer one in the phone's slot.
        // AlarmMirror finds 1.18's armed fire and reports the state as not migrated.
        for (long left : new long[]{T0 - H, T0 + 3 * MIN}) {
            AlarmCore.State s = new AlarmCore.State();
            s.snooze = left;
            s.t = T0 + 8 * MIN;
            AlarmCore.phoneUpdate(s, T0 + 9 * H, T0);
            eq(T0 + 9 * H, s.t, "the phone's alarm");
            eq(T0 + 8 * MIN, s.snooze, "1.18's snooze is kept apart from it");
        }
        // 1.18 saved another alarm, or alarm sync was switched off and on there: 1.19's snooze is gone.
        for (long saved : new long[]{0, T0 + 5 * H}) {
            AlarmCore.State s = new AlarmCore.State();
            s.snooze = T0 + 3 * MIN;
            s.t = saved;
            AlarmCore.rearm(s, T0);
            eq(0L, s.snooze, "1.19's snooze does not come back");
            eq(saved, s.t, "1.18's alarm stays");
        }
        // 1.19 did the last change itself: its snooze stays.
        AlarmCore.State own = new AlarmCore.State();
        own.slots = true;
        own.snooze = T0 + 3 * MIN;
        AlarmCore.rearm(own, T0);
        eq(T0 + 3 * MIN, own.snooze, "1.19's own snooze is kept");
    }

    static void manyFailedStartsKeepTheAlertShowing() {
        // However many starts fail before their reports arrive, the alert showing is not forgotten.
        Sim sim = quiet(true);
        sim.localRing();
        int shown = sim.screenGen;
        for (int i = 0; i < 20; i++) {
            sim.failNextStart = true;
            sim.forcedReportDelay = 2 * S;
            sim.watchPhoneRing("p" + i, i + 1);
            sim.runUntil(sim.now + 50);
        }
        sim.runUntil(sim.now + 3 * S);
        eq(ForkOwner.Kind.LOCAL, sim.owner.kind(), "the watch's own ring is current again");
        sim.forkUserAction(shown, true);
        sim.runUntil(sim.now + 5 * S);
        check(sim.disk.snooze > 0, "and its Snooze counts");
        // The history does not grow: a replaced alert is dropped after a minute.
        long a = sim.owner.rang("a", 101, sim.now);
        long b = sim.owner.rang("b", 102, sim.now);
        sim.owner.rang("c", 103, sim.now + 2 * MIN);
        check(!sim.owner.knows(a) && sim.owner.knows(b), "a was replaced 2 min ago, b just now");
        check(sim.violations.isEmpty(), "no violation: " + sim.violations);
    }

    static void failedStartKeepsAReplacedAlertGone() {
        // b replaced a on screen and the user dismissed b. c then fails to start: nothing shows, so a
        // does not come back as the current alert.
        Sim sim = quiet(true);
        sim.watchPhoneRing("a", 1);
        sim.watchPhoneRing("b", 2);
        sim.forcedActionDelay = 10;
        sim.forkUserAction(sim.screenGen, false);
        sim.runUntil(sim.now + S);
        sim.failNextStart = true;
        sim.watchPhoneRing("c", 3);
        sim.runUntil(sim.now + S);
        eq(ForkOwner.Kind.NONE, sim.owner.kind(), "no alert is current");
        check(sim.owner.freeForLocal(sim.now), "the fork is free");
        check(sim.violations.isEmpty(), "no violation: " + sim.violations);
    }

    static void ringerActionStaysWithItsOwner() {
        // AlarmRinger rings the watch's own ring; its Snooze is handled after a phone ring took over.
        Sim sim = quiet(false);
        sim.phoneRingId = "clock";
        sim.phoneRing = 5;
        sim.localRing();
        sim.forcedPressDelay = 500;
        sim.ringerUserAction(sim.ringerGen, true);
        sim.watchPhoneRing("clock", 5);
        sim.runUntil(sim.now + 2 * S);
        check(sim.disk.snooze > 0, "the watch's own ring is snoozed");
        check(sim.ringerOn, "the phone ring keeps sounding");
        eq("clock", sim.phoneRingId, "and the phone's alarm was left alone");
        check(sim.ringer.current().phone, "the phone ring owns the ringer");
        check(sim.violations.isEmpty(), "no violation: " + sim.violations);
        // A button that outlives its ring does nothing.
        long old = sim.ringer.current().number;
        sim.watchPhoneStop("clock", 5);
        check(!sim.ringerOn, "stopped");
        sim.localRing();
        check(sim.ringer.userAction(old) == null && sim.ringer.ringing(), "an old button does not reach the next ring");
    }

    static void forkLateReportKeepsANewerStart() {
        // p1's first start fails; the phone replays p1 under the same name and that start shows, before
        // the report of the first arrives. p1 keeps the fork, alone or after p2 replaced it.
        for (boolean replaced : new boolean[]{false, true}) {
            Sim sim = quiet(true);
            sim.failNextStart = true;
            sim.forcedReportDelay = S;
            sim.watchPhoneRing("p1");
            sim.runUntil(sim.now + 200);
            sim.watchPhoneRing("p1");
            int p1 = sim.screenGen;
            sim.runUntil(sim.now + 200);
            if (replaced) {
                sim.forcedActionDelay = 2 * S;
                sim.forkUserAction(p1, false);
                sim.watchPhoneRing("p2");
            }
            sim.runUntil(sim.now + S);
            check(!sim.ringerOn, "the replay shows: nothing else rings");
            eq(replaced ? "p2" : "p1", sim.owner.phoneId(), "the shown alert keeps the fork");
            if (!replaced) sim.watchPhoneStop("p1");
            sim.runUntil(sim.now + 5 * S);
            check(sim.violations.isEmpty(), "stop and action reach p1: " + sim.violations);
        }
    }

    static void forkOlderSnoozeKeepsTheNewer() {
        for (boolean snoozeNewer : new boolean[]{true, false}) {
            Sim sim = quiet(true);
            sim.localRing();
            sim.forcedActionDelay = 5 * S;
            sim.forkUserAction(sim.screenGen, true);
            sim.runUntil(sim.now + S);
            sim.localRing();
            sim.forcedActionDelay = 10;
            sim.forkUserAction(sim.screenGen, snoozeNewer);
            sim.runUntil(sim.now + S);
            long newer = sim.disk.snooze;
            eq(snoozeNewer, newer > 0, "the newer ring's action");
            sim.runUntil(sim.now + 5 * S);
            if (snoozeNewer) eq(newer, sim.disk.snooze, "the older Snooze does not replace the newer");
            else check(sim.disk.snooze > 0, "after a Dismiss of the newer ring, the older Snooze counts");
            check(sim.violations.isEmpty(), "no violation: " + sim.violations);
        }
    }

    static void failedLocalStartStillRings() {
        // 0: the start works; 1: it fails and is reported; 2: it fails and the report is lost, which
        // the reference model must not take for a ring.
        for (int mode = 0; mode < 3; mode++) {
            Sim sim = quiet(true);
            sim.watchNext(T0 + MIN);
            sim.failNextStart = mode > 0;
            sim.loseFailReports = mode == 2;
            sim.runUntil(T0 + MIN + G + MIN);
            eq(mode == 0 ? 1 : 0, sim.screenKind, "shown in the fork, mode " + mode);
            eq(mode == 1, sim.ringerOn, "AlarmRinger rings what the fork could not, mode " + mode);
            Model m = new Model();
            m.check(sim.trace, sim.now);
            boolean flagged = m.errors.stream().anyMatch(e -> e.contains("no ring for due"));
            eq(mode == 2, flagged, "a silent failure is flagged, mode " + mode + ": " + m.errors);
        }
    }

    static void lateReceiverIsFlagged() {
        // The reference model checks when an occurrence was handled, not only that it was.
        for (long late : new long[]{3 * S, 30 * S}) {
            Sim sim = quiet(false);
            sim.watchNext(T0 + MIN);
            sim.receiverDelayOverride(T0 + MIN + G + late);
            sim.runUntil(T0 + MIN + G + MIN);
            Model m = new Model();
            m.check(sim.trace, sim.now);
            boolean flagged = m.errors.stream().anyMatch(e -> e.contains("handled late"));
            eq(late > MAX_DELIVERY, flagged, "a receiver " + late / S + " s after the fire time");
        }
    }

    /** #57: another app's alarm clock, or a snooze without a show intent, hid the Clock app's ring. */
    static void anotherAppsAlarmKeepsTheRing() {
        Sim sim = new Sim(5, false, true);
        sim.pRefuseSend = 0;
        sim.autoUser = false;
        sim.disk.slots = true;
        sim.linkUp();
        sim.setTruth(T0 + 30 * MIN);
        sim.runUntil(T0 + 10 * S);
        eq(T0 + 30 * MIN, sim.disk.t, "the ring reaches the watch");
        sim.otherAlarm(sim.now + 5 * MIN);
        sim.runUntil(sim.now + 10 * S);
        eq(T0 + 30 * MIN, sim.disk.t, "kept while another app's alarm clock comes first");
        sim.setTruth(T0 + 40 * MIN);
        sim.runUntil(sim.now + 10 * S);
        eq(T0 + 40 * MIN, sim.disk.t, "an edit behind the other alarm clock arrives");
        sim.otherAlarm(T0 + 40 * MIN);
        sim.runUntil(sim.now + 10 * S);
        eq(T0 + 40 * MIN, sim.disk.t, "the same time without an owner");
        sim.setTruth(0);
        sim.runUntil(sim.now + 10 * S);
        eq(0L, sim.disk.t, "alarm off: Xiaomi's explicit zero clears it");
        // An edit behind another alarm clock: Xiaomi writes the new time late and without a callback.
        sim.setTruth(T0 + 9 * H);
        sim.runUntil(sim.now + 20 * S);
        sim.truth = T0 + 8 * H;
        sim.otherAlarm(sim.now + 10 * MIN);
        sim.at(sim.now + 6 * S, () -> sim.vendor = T0 + 8 * H);
        sim.runUntil(sim.now + 20 * S);
        eq(T0 + 8 * H, sim.disk.t, "the follow-up read catches the late setting");
    }

    static void publisherSendsSettledRequests() {
        Sim sim = new Sim(3, false, true);
        sim.pRefuseSend = 0;
        sim.autoUser = false;
        sim.disk.slots = true;
        sim.vendor = T0 + 20 * H; // Xiaomi's setting still names the previous ring
        sim.linkUp();
        sim.runUntil(T0 + 5 * S);
        // The ring moves to +9 h; Android's callback comes, Xiaomi writes its setting 6 s later
        // without a callback. The follow-up read after the wide pair settles catches it.
        sim.truth = T0 + 9 * H;
        sim.phoneCallback();
        sim.at(sim.now + 6 * S, () -> sim.vendor = T0 + 9 * H);
        sim.runUntil(sim.now + 20 * S);
        eq(T0 + 9 * H, sim.disk.t, "the real ring reaches the watch without a second callback");
        // A refused send is not recorded: the next read (here the follow-up timer) sends it, no hello needed.
        sim.pRefuseSend = 1;
        sim.truth = T0 + 10 * H;
        sim.vendor = T0 + 10 * H;
        sim.phoneCallback();
        sim.runUntil(sim.now + 3 * S);
        eq(T0 + 9 * H, sim.disk.t, "refused");
        sim.pRefuseSend = 0;
        sim.runUntil(sim.now + 12 * S);
        eq(T0 + 10 * H, sim.disk.t, "sent by the next read");
        // The watch lost its copy (alarm sync off and on). The send its hello asks for is refused:
        // the next timer read sends it although the queue had accepted the same time before.
        sim.truth = T0 + 9 * H;
        sim.vendor = T0 + 9 * H;
        sim.reported = sim.androidReported();
        sim.phoneCallback();
        sim.runUntil(sim.now + 3 * S);
        eq(T0 + 9 * H, sim.disk.t, "accepted");
        sim.disk.t = 0;
        sim.pRefuseSend = 1;
        sim.phoneRead(false);
        sim.runUntil(sim.now + 3 * S);
        eq(0L, sim.disk.t, "refused");
        sim.pRefuseSend = 0;
        sim.runUntil(sim.now + 12 * S);
        eq(T0 + 9 * H, sim.disk.t, "restored by the follow-up");
    }

    static void unchangedDueTimeStillRings() {
        Sim sim = quiet(false);
        sim.watchNext(T0 + MIN);
        // The fire is dispatched; a hello resends the same time before the receiver runs.
        sim.runUntil(T0 + MIN + G - 1);
        sim.receiverDelayOverride(T0 + MIN + G + 3 * S);
        sim.runUntil(T0 + MIN + G + S);
        sim.watchNext(T0 + MIN);
        sim.runUntil(T0 + MIN + G + 5 * S);
        check(sim.ringerOn, "the unchanged time keeps its occurrence and rings");
        verify(sim, "unchanged due time");
    }

    /** {@link AlarmNextPublisher} rules the simulation cannot see (the ring history's learning). */
    static void publisherRules() {
        long w = 90 * MIN; // a wide (Xiaomi) pair: the alarm clock 90 min before the ring
        AlarmNextPublisher p = new AlarmNextPublisher();
        AlarmNextPublisher.Step s = p.read(false, T0, T0 + w, 0);
        check(s.retryIn > 0 && s.learn && !s.send, "a new wide pair settles first; the request may teach the history");
        s = p.read(true, T0, T0 + w, 2 * S);
        check(s.learn && s.send, "the settling retry still handles the request");
        check(s.followUpIn == AlarmNextPublisher.FOLLOW_UP_MS, "one follow-up for a wide pair");
        p.accepted(T0 + w);
        s = p.read(true, T0, T0 + w, 12 * S);
        check(!s.learn && !s.send && s.followUpIn < 0, "the follow-up neither teaches nor resends an unchanged time");
        s = p.read(false, T0, T0 + w, 13 * S);
        check(s.learn && s.send, "a callback or hello always sends");
        s = p.read(false, T0 + H, T0 + H, 14 * S);
        check(s.send && s.cancelFollowUp && s.retryIn < 0, "a narrow pair sends at once and cancels the follow-up");
        // A refused send is not recorded, so a timer read retries it.
        AlarmNextPublisher q = new AlarmNextPublisher();
        q.read(false, T0 + H, T0 + H, 0);
        s = q.read(true, T0 + H, T0 + H, S);
        check(s.send, "not accepted yet: a timer read sends it");
        // A refused request for a time accepted earlier stays pending until it is accepted. The
        // timer read that retries it does not teach the history.
        q.accepted(T0 + H);
        s = q.read(false, T0 + H, T0 + H, 2 * S);
        check(s.learn && s.send, "the request sends");
        s = q.read(true, T0 + H, T0 + H, 3 * S);
        check(!s.learn && s.send, "refused: the timer read sends again, without learning");
        q.accepted(T0 + H);
        s = q.read(true, T0 + H, T0 + H, 4 * S);
        check(!s.send, "accepted: not resent");
    }

    public static void main(String[] args) {
        TestKit k = new TestKit("AlarmSimTest");
        k.run("a watch snooze survives phone updates and reconnects", AlarmSimTest::snoozeSurvivesPhoneUpdates);
        k.run("a time replaced before its fire is handled does not ring", AlarmSimTest::replacedBeforeDeliveryDoesNotRing);
        k.run("a refused arming recovers on the permission broadcast", AlarmSimTest::refusedArmingRecoversOnPermission);
        k.run("a reboot drops only stale occurrences", AlarmSimTest::rebootDropsOnlyStale);
        k.run("duplicate and early fires are dropped", AlarmSimTest::duplicateAndEarlyFiresDropped);
        k.run("the first phone update settles a 1.18 copy", AlarmSimTest::legacyCopySettled);
        k.run("the fork keeps phone alerts and the watch's rings apart", AlarmSimTest::forkKeepsOwnersApart);
        k.run("the fork's delayed stop never reaches a newer alert", AlarmSimTest::forkDelayedStopNotOnNewerAlert);
        k.run("a late fork action reaches the alert it was taken on", AlarmSimTest::forkLateActionKeepsItsAlert);
        k.run("a replayed or ended ring keeps a late action where it belongs", AlarmSimTest::forkLateActionAfterReplayOrStop);
        k.run("each of the watch's rings in the fork has its own name", AlarmSimTest::forkLocalRingsHaveTheirOwnNames);
        k.run("a start that fails inside the fork gives the alert back", AlarmSimTest::forkFailedStartGivesTheAlertBack);
        k.run("a failed start the phone already stopped stays silent", AlarmSimTest::failedStartStoppedByThePhoneStaysSilent);
        k.run("a late stop leaves a newer alert in the fork", AlarmSimTest::lateForkStopKeepsANewerAlert);
        k.run("an action stays with its ring when the id is reused", AlarmSimTest::actionStaysWithItsRingOfAReusedId);
        k.run("a sync of two live rings keeps their names", AlarmSimTest::syncOfTwoLiveRingsKeepsTheirNames);
        k.run("overlapping failed starts give the alert back", AlarmSimTest::overlappingFailedStartsGiveTheAlertBack);
        k.run("a refused start keeps what a stop ends", AlarmSimTest::refusedStartKeepsTheStopTarget);
        k.run("a stop that overtakes its start gives the alert back", AlarmSimTest::stopBeforeItsStartGivesTheAlertBack);
        k.run("a stop that overtakes several replays silences them", AlarmSimTest::stopOvertakesSeveralReplays);
        k.run("a replay that fails after the Snooze stays silent", AlarmSimTest::failedReplayAfterTheSnoozeStaysSilent);
        k.run("a handled action retires what its alert replaced", AlarmSimTest::handledActionRetiresWhatItsAlertReplaced);
        k.run("an older start that arrives last keeps the newer alert", AlarmSimTest::lateOlderStartKeepsTheNewerAlert);
        k.run("an older Snooze does not move the ringer's newer one", AlarmSimTest::olderSnoozeKeepsTheRingersNewer);
        k.run("a Snooze counts after the clock went back", AlarmSimTest::snoozeAfterTheClockWentBack);
        k.run("a downgrade to 1.18 and back keeps its snooze", AlarmSimTest::downgradeAndBackKeepsTheSnooze);
        k.run("many overlapping failed starts keep the alert showing", AlarmSimTest::manyFailedStartsKeepTheAlertShowing);
        k.run("a failed start does not bring a replaced alert back", AlarmSimTest::failedStartKeepsAReplacedAlertGone);
        k.run("a button of AlarmRinger acts on the ring it showed", AlarmSimTest::ringerActionStaysWithItsOwner);
        k.run("a late failure report keeps a newer start", AlarmSimTest::forkLateReportKeepsANewerStart);
        k.run("an older ring's late Snooze keeps the newer one", AlarmSimTest::forkOlderSnoozeKeepsTheNewer);
        k.run("a local ring the fork cannot start rings in AlarmRinger", AlarmSimTest::failedLocalStartStillRings);
        k.run("the reference model flags a late receiver", AlarmSimTest::lateReceiverIsFlagged);
        k.run("the phone sends settled requests and retries refused sends", AlarmSimTest::publisherSendsSettledRequests);
        k.run("an unchanged time due before its fire is handled still rings", AlarmSimTest::unchangedDueTimeStillRings);
        k.run("phone publisher rules", AlarmSimTest::publisherRules);
        int runs = Integer.getInteger("sim.runs", 300);
        k.run("random runs: AlarmRinger, plain Clock (" + runs + ")", () -> randomRuns(false, false, runs));
        k.run("random runs: fork, plain Clock (" + runs + ")", () -> randomRuns(true, false, runs));
        k.run("another app's alarm clock keeps the ring", AlarmSimTest::anotherAppsAlarmKeepsTheRing);
        k.run("random runs: AlarmRinger, Xiaomi Clock (" + runs + ")", () -> randomRuns(false, true, runs));
        k.run("random runs: fork, Xiaomi Clock (" + runs + ")", () -> randomRuns(true, true, runs));
        System.exit(k.finish());
    }
}
