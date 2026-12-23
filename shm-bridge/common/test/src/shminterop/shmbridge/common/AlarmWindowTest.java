package shminterop.shmbridge.common;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

import shminterop.shmbridge.common.AlarmWindow.Verdict;

/** Host tests of {@link AlarmWindow}. */
public final class AlarmWindowTest {

    static final long MIN = 60_000L, H = 60 * MIN;
    static final long T = 1_800_000_000_000L;

    static AlarmWindow with(long now, long... ts) {
        AlarmWindow w = new AlarmWindow();
        for (long t : ts) w.record(t, now);
        return w;
    }

    static void reminderIsEarly() {
        eq(Verdict.EARLY, with(T - 2 * H, T).decide(T - H), "1 h before");
        eq(Verdict.EARLY, with(T - 2 * H, T).decide(T - 15 * MIN), "15 min before");
        eq(Verdict.UNKNOWN, with(T - H, T).decide(T - H), "trigger first recorded at the post time");
        eq(T, with(T - H, T).nearestFuture(T - H), "nearest future");
    }

    static void ringIsMatch() {
        AlarmWindow w = with(T - H, T);
        eq(Verdict.MATCH, w.decide(T), "at T");
        eq(Verdict.MATCH, w.decide(T - 30_000), "T-30 s");
        eq(Verdict.MATCH, w.decide(T - AlarmWindow.BEFORE_MS), "edge before");
        eq(Verdict.MATCH, w.decide(T + 5 * MIN), "late post");
        eq(Verdict.MATCH, w.decide(T + AlarmWindow.AFTER_MS), "edge after");
    }

    static void ringAfterNextAdvanced() {
        long next = T + 24 * H;
        AlarmWindow w = with(T - H, T);
        w.record(next, T + 1000);  // Clock already advanced to tomorrow
        eq(Verdict.MATCH, w.decide(T + 2000), "ring at T with tomorrow known");
        eq(Verdict.UNKNOWN, w.decide(T + AlarmWindow.AFTER_MS + MIN), "tomorrow is too far ahead for a pre-alert");
    }

    static void twoAlarmsCloseTogether() {
        long first = T - 75 * MIN;  // e.g. 05:00, second alarm T = 06:15
        AlarmWindow w = with(first - H, first);
        w.record(T, first + 1000);  // the first one fired, the Clock app moved on to T
        eq(Verdict.EARLY, w.decide(T - H), "reminder of the second alarm 15 min after the first");
        eq(Verdict.MATCH, w.decide(T), "second alarm rings");
    }

    static void snoozeIsRecorded() {
        AlarmWindow w = with(T - H, T);
        long snooze = T + 10 * MIN;
        w.record(snooze, T + MIN);  // the snoozed instance becomes the next alarm clock
        eq(Verdict.MATCH, w.decide(snooze), "snoozed ring");
    }

    static void liveRingAfterWideGap() {
        AlarmWindow w = new AlarmWindow();
        long vendor = T + AlarmWindow.PRE_ALERT_MAX_MS + 1000;
        long resolved = AlarmWindow.realTrigger(T, vendor);
        eq(vendor, resolved, "offline candidate");
        w.record(AlarmWindow.notificationTrigger(T, resolved), T - MIN);
        eq(Verdict.MATCH, w.decide(T + 5000, T + 5000), "late live ring crosses cutoff");
        eq(Verdict.MATCH, w.decide(T + 5000, T + MIN), "replay remains a ring");
        long edge = T + AlarmWindow.PRE_ALERT_MAX_MS;
        eq(edge, AlarmWindow.notificationTrigger(T, edge), "inclusive pre-alert limit");
        eq(T, AlarmWindow.notificationTrigger(T, edge + 1), "one millisecond beyond limit");
        w.record(AlarmWindow.notificationTrigger(T, edge + 1), T + 5000);
        eq(Verdict.MATCH, w.decide(T + 5000, T + MIN), "live refresh preserves the ring");
        eq(T + H, AlarmWindow.notificationTrigger(T, T + H), "ordinary pre-alert");
        eq(0L, AlarmWindow.notificationTrigger(T, 0), "explicit clear");
    }

    static void bedtimeAfterMorningAlarm() {
        AlarmWindow.ScheduleCheck check = new AlarmWindow.ScheduleCheck();
        long wait = AlarmWindow.ScheduleCheck.SETTLE_MS;
        long bedtime = T - 9 * H; // 22:00 before a 07:00 wake-up
        eq(true, check.ready(T - H, T, 0), "06:00 pre-alert");
        long fallback = AlarmWindow.realTrigger(bedtime, T);
        eq(T, fallback, "22:00 bedtime never replaces 07:00");
        eq(false, check.ready(bedtime, fallback, 1), "confirm bedtime");
        eq(true, check.ready(bedtime, fallback, wait + 1), "morning fallback");
        eq(true, check.takeFollowUp(), "verify a possible delayed edit");
        eq(true, check.ready(bedtime, fallback, wait + 2), "unchanged");
        eq(false, check.takeFollowUp(), "no polling loop");
        eq(true, check.ready(bedtime, bedtime, wait + 3), "vendor confirms real edit");
        eq(false, check.ready(bedtime, T, wait + 4), "new conflict");
        eq(true, check.ready(0, 0, wait + 5), "cancel all");
        eq(false, check.takeFollowUp(), "cancel retires evidence");
        eq(false, check.ready(bedtime, T, 3 * wait), "same pair needs fresh confirmation");
        eq(false, new AlarmWindow.ScheduleCheck().ready(bedtime, T, 0), "restart");
    }

    static void preAlertBoundary() {
        long post = T + 5000;
        long[] gaps = {AlarmWindow.PRE_ALERT_MAX_MS - 1, AlarmWindow.PRE_ALERT_MAX_MS,
                AlarmWindow.PRE_ALERT_MAX_MS + 1};
        Verdict[] want = {Verdict.EARLY, Verdict.EARLY, Verdict.MATCH};
        for (int i = 0; i < gaps.length; i++) {
            AlarmWindow w = new AlarmWindow();
            w.record(AlarmWindow.notificationTrigger(T, T + gaps[i]), T - MIN);
            eq(want[i], w.decide(post, post), "live, gap " + gaps[i]);
            eq(want[i], w.decide(post, T + MIN), "replay, gap " + gaps[i]);
        }
    }

    static void timerReadsResendOnlyChanges() {
        AlarmWindow.ScheduleCheck check = new AlarmWindow.ScheduleCheck();
        eq(true, check.shouldSend(T, true), "nothing sent yet");
        eq(true, check.shouldSend(T, false), "first request");
        eq(true, check.shouldSend(T, true), "refused send is retried");
        check.sent(T);
        eq(false, check.shouldSend(T, true), "follow-up keeps a watch snooze");
        eq(true, check.shouldSend(T, false), "hello resends");
        eq(true, check.shouldSend(T - H, true), "delayed edit sent");
        check.sent(0);
        eq(false, check.shouldSend(0, true), "cancel not repeated");
        eq(true, check.shouldSend(T, true), "new time after cancel");
    }

    static void changingSchedule() {
        AlarmWindow.ScheduleCheck check = new AlarmWindow.ScheduleCheck();
        long wait = AlarmWindow.ScheduleCheck.SETTLE_MS;
        eq(true, check.ready(T, T, 0), "original alarm");
        eq(false, check.ready(T - 3 * H, T, 1), "old vendor time after edit");
        eq(false, check.ready(T - 3 * H, T, 2), "duplicate broadcast");
        eq(true, check.ready(T - 3 * H, T - 3 * H, 3), "corrected time immediately");
        eq(false, check.ready(T - 8 * H, T, 4), "bedtime needs confirmation");
        eq(false, check.ready(T - 8 * H, T + H, wait + 4), "changed vendor restarts check");
        eq(true, check.ready(T - 8 * H, T + H, 2 * wait + 4), "stable bedtime");
        eq(true, check.ready(T - 8 * H, 0, 2 * wait + 5), "clear immediately");
    }

    static void ringBehindAnotherApp() {
        long now = T - H;
        eq(T, AlarmWindow.behindAnother(T - 1445, T, now), "another app's alarm clock just before the ring");
        eq(T, AlarmWindow.behindAnother(T, T, now), "same time, no show intent");
        eq(T, AlarmWindow.behindAnother(T + 999, T, now), "same time, rounded");
        eq(0L, AlarmWindow.behindAnother(T, 0, now), "no ring");
        eq(-1L, AlarmWindow.behindAnother(T, -1, now), "no setting");
        eq(-1L, AlarmWindow.behindAnother(T + 1001, T, now), "stale: Android would report an earlier ring");
        eq(-1L, AlarmWindow.behindAnother(now + 500, now, now), "already past");
    }

    /** #57: the snooze had no show intent, so its ring was judged against the next alarm alone. */
    static void snoozeWithoutOwner() {
        AlarmWindow w = with(T - H, T);
        long snooze = T + 15 * MIN, next = snooze + 30 * MIN;
        w.record(next, T + 1000);
        eq(Verdict.EARLY, w.decide(snooze), "unknown snooze");
        w.record(AlarmWindow.behindAnother(snooze, snooze, T + MIN), T + MIN);
        eq(Verdict.MATCH, w.decide(snooze), "snooze from the setting");
    }

    static void realTriggerFromVendorValue() {
        eq(T, AlarmWindow.realTrigger(T - H, T), "1 h pre-alert reported");
        eq(T, AlarmWindow.realTrigger(T - 15 * MIN, T), "15 min pre-alert reported");
        eq(T, AlarmWindow.realTrigger(T, T), "real alarm reported");
        eq(T, AlarmWindow.realTrigger(T, -1), "no vendor value");
        eq(0L, AlarmWindow.realTrigger(T, 0), "bedtime only");
        eq(T, AlarmWindow.realTrigger(T, T - H), "stale vendor value before the trigger");
        eq(T, AlarmWindow.realTrigger(T - 7 * H - 45 * MIN, T), "bedtime before morning ring");
    }

    static void movedAlarmIsDropped() {
        long old = T - H;  // 07:00 moved to T = 08:00 before it fired
        AlarmWindow w = with(T - 2 * H, old);
        w.record(T, T - 90 * MIN);
        eq(1, w.size(), "superseded future trigger dropped");
        eq(Verdict.EARLY, w.decide(old), "1 h pre-alert of the moved alarm");
        eq(Verdict.MATCH, w.decide(T), "moved alarm rings");
    }

    static void imminentTriggerKept() {
        AlarmWindow w = with(T - H, T);
        w.record(T + 24 * H, T - MIN);  // the Clock app moved on a minute before firing
        eq(Verdict.MATCH, w.decide(T), "ring at T still matches");
    }

    static void triggerLearnedAfterThePost() {
        // The bridge starts at T + 5 min while the alarm rings; the Clock app already moved on.
        AlarmWindow w = new AlarmWindow();
        w.record(T + 24 * H, T + 5 * MIN);
        eq(Verdict.UNKNOWN, w.decide(T, T + 5 * MIN), "ring posted before the trigger was known");
        // The successor recorded just after the ring was posted (the Clock app moved on at fire).
        AlarmWindow r = new AlarmWindow();
        r.record(T + 24 * H, T + 100);
        eq(Verdict.UNKNOWN, r.decide(T, T + 200), "successor learned right after the post");
        AlarmWindow k = new AlarmWindow();
        k.record(T, T - 2 * H);
        eq(Verdict.EARLY, k.decide(T - H, T - H + 300), "reminder, trigger known before the post");
        eq(Verdict.EARLY, AlarmWindow.parse(Long.toString(T)).decide(T - H, T - H),
                "old format counts as known");
    }

    static void replayJudgedByPostTime() {
        AlarmWindow w = with(T - H, T);
        w.record(T + 24 * H, T + 1000);
        eq(Verdict.MATCH, w.decide(T, T + 15 * MIN), "ring replayed 15 min later");
    }

    static void cancelledAlarmForgotten() {
        AlarmWindow w = with(T - H, T);       // alarm A at T (07:00)
        w.forgetFuture(T - 10 * MIN);          // A cancelled at 06:50, no next alarm
        long b = T + 20 * MIN;                 // alarm B set at 07:01 for 07:20
        w.record(b, T + MIN);
        eq(Verdict.EARLY, w.decide(T + 5 * MIN, T + 5 * MIN), "B's pre-alert at 07:05");
        AlarmWindow r = with(T - H, T);
        r.forgetFuture(T + MIN);               // reached triggers stay
        eq(Verdict.MATCH, r.decide(T + 5 * MIN, T + 5 * MIN), "reached trigger kept");
    }

    static void farTriggerIsNotAPreAlert() {
        AlarmWindow w = with(T - 3 * H, T);
        eq(Verdict.EARLY, w.decide(T - AlarmWindow.PRE_ALERT_MAX_MS), "pre-alert at the longest lead");
        eq(Verdict.UNKNOWN, w.decide(T - AlarmWindow.PRE_ALERT_MAX_MS - MIN), "beyond any pre-alert lead");
    }

    static void unknownCases() {
        eq(Verdict.UNKNOWN, new AlarmWindow().decide(T), "empty");
        AlarmWindow stale = with(T, T - 10 * H, T - 5 * H);
        eq(Verdict.UNKNOWN, stale.decide(T), "only stale past entries");
        eq(0L, stale.nearestFuture(T), "no future");
    }

    static void pruning() {
        AlarmWindow w = with(T, T - 1000);
        eq(1, w.size(), "kept");
        eq(Verdict.UNKNOWN, w.decide(T - 1000 + AlarmWindow.KEEP_MS + 1), "pruned by decide");
        eq(0, w.size(), "gone");
        AlarmWindow w2 = new AlarmWindow();
        w2.record(T, T);
        w2.record(T + 25 * H, T + 25 * H + 1);  // prunes T
        eq(1, w2.size(), "old entry pruned on record");
    }

    static void roundTripAndGarbage() {
        AlarmWindow w = with(T, T - 2 * H, T + H);
        AlarmWindow r = AlarmWindow.parse(w.serialize());
        eq(w.serialize(), r.serialize(), "round trip");
        AlarmWindow g = AlarmWindow.parse("abc,,-5,0, " + (T + H) + ",1.5," + (T + H) + ",zz");
        eq((T + H) + ":0", g.serialize(), "garbage skipped, deduped, old format recorded at 0");
        AlarmWindow n = AlarmWindow.parse((T + H) + ":" + T + "," + T + ":1:2," + (T + 2 * H) + ":-1");
        eq((T + H) + ":" + T, n.serialize(), "new format kept, malformed pairs skipped");
        eq(0, AlarmWindow.parse(null).size(), "null");
        eq("", new AlarmWindow().serialize(), "empty serialize");
    }

    static void dedupeAndCap() {
        AlarmWindow w = new AlarmWindow();
        w.record(T, T - H);
        w.record(T, T - H);
        w.record(0, T - H);
        w.record(-1, T - H);
        eq(1, w.size(), "dedupe and non-positive ignored");
        AlarmWindow c = new AlarmWindow();
        for (int i = 0; i < 40; i++) c.record(T + i * MIN, T + i * MIN);  // each one reached
        eq(AlarmWindow.MAX_ENTRIES, c.size(), "cap");
        check(!c.serialize().contains(Long.toString(T) + ":"), "oldest dropped");
        check(c.serialize().contains(Long.toString(T + 39 * MIN)), "newest kept");
    }

    public static void main(String[] args) {
        TestKit k = new TestKit("AlarmWindowTest");
        k.run("pre-alarm reminders are early", AlarmWindowTest::reminderIsEarly);
        k.run("ring inside the window matches", AlarmWindowTest::ringIsMatch);
        k.run("ring matches after next alarm advanced", AlarmWindowTest::ringAfterNextAdvanced);
        k.run("reminder of a second alarm right after the first", AlarmWindowTest::twoAlarmsCloseTogether);
        k.run("snoozed ring", AlarmWindowTest::snoozeIsRecorded);
        k.run("moved alarm drops the old trigger", AlarmWindowTest::movedAlarmIsDropped);
        k.run("imminent trigger kept", AlarmWindowTest::imminentTriggerKept);
        k.run("trigger learned after the post", AlarmWindowTest::triggerLearnedAfterThePost);
        k.run("replay judged by post time", AlarmWindowTest::replayJudgedByPostTime);
        k.run("cancelled alarm forgotten", AlarmWindowTest::cancelledAlarmForgotten);
        k.run("far trigger is not a pre-alert", AlarmWindowTest::farTriggerIsNotAPreAlert);
        k.run("live ring after wide gap", AlarmWindowTest::liveRingAfterWideGap);
        k.run("bedtime after morning alarm", AlarmWindowTest::bedtimeAfterMorningAlarm);
        k.run("changing Xiaomi schedule", AlarmWindowTest::changingSchedule);
        k.run("pre-alert boundary, live and replay", AlarmWindowTest::preAlertBoundary);
        k.run("timer re-reads resend only changes", AlarmWindowTest::timerReadsResendOnlyChanges);
        k.run("real trigger from the vendor value", AlarmWindowTest::realTriggerFromVendorValue);
        k.run("ring behind another app's alarm clock", AlarmWindowTest::ringBehindAnotherApp);
        k.run("snooze without an owner", AlarmWindowTest::snoozeWithoutOwner);
        k.run("no knowledge is unknown", AlarmWindowTest::unknownCases);
        k.run("old entries are pruned", AlarmWindowTest::pruning);
        k.run("serialize/parse round trip and garbage", AlarmWindowTest::roundTripAndGarbage);
        k.run("dedupe and cap", AlarmWindowTest::dedupeAndCap);
        System.exit(k.finish());
    }
}
