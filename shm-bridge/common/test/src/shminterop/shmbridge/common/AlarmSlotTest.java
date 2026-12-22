package shminterop.shmbridge.common;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

/** Host tests of {@link AlarmSlot}. */
public final class AlarmSlotTest {

    static final long MIN = 60_000L, H = 60 * MIN;
    static final long T = 1_800_000_000_000L;
    static final long G = AlarmSlot.GRACE_MS;

    static void earlierLiveOccurrenceIsArmed() {
        long snooze = T - H + 10 * MIN;
        eq(snooze, AlarmSlot.next(T, snooze, T - H), "snooze before the phone alarm");
        eq(T, AlarmSlot.next(T, T + 10 * MIN, T - H), "phone alarm before the snooze");
        eq(T, AlarmSlot.next(T, 0, T - H), "phone alarm only");
        eq(snooze, AlarmSlot.next(0, snooze, T - H), "snooze only");
        eq(0L, AlarmSlot.next(0, 0, T - H), "nothing");
    }

    static void phoneUpdateKeepsTheSnooze() {
        // A watch-only ring was snoozed to S; the phone then moves its own alarm. Each
        // update replaces only the phone's occurrence, so S stays armed while it is the earlier one.
        long now = T - H, s = now + 10 * MIN;
        eq(s, AlarmSlot.next(T + 24 * H, s, now), "phone alarm moved to tomorrow");
        eq(s, AlarmSlot.next(0, s, now), "phone alarm cleared");
        eq(now + 5 * MIN, AlarmSlot.next(now + 5 * MIN, s, now), "phone alarm moved before the snooze");
        eq(s, AlarmSlot.next(T, s, now + 6 * MIN), "phone alarm fired and cleared: the snooze is next");
    }

    static void pastOccurrencesAreNotArmed() {
        check(AlarmSlot.live(T, T + G - 1), "fire time still ahead");
        check(!AlarmSlot.live(T, T + G), "fire time reached");
        check(!AlarmSlot.live(0, T), "unset");
        eq(T + H, AlarmSlot.next(T - MIN, T + H, T), "past snooze skipped");
        eq(T + H, AlarmSlot.next(T + H, T - MIN, T), "past phone alarm skipped");
        eq(0L, AlarmSlot.next(T - MIN, T - MIN, T), "both past");
    }

    static void staleFireIsDropped() {
        long oldFire = AlarmSlot.fireAt(T), newFire = AlarmSlot.fireAt(T + 30 * MIN);
        check(AlarmSlot.current(oldFire, oldFire, oldFire), "fire for the armed occurrence");
        check(AlarmSlot.current(oldFire, oldFire, oldFire + 10 * MIN), "late delivery of the armed occurrence");
        check(!AlarmSlot.current(oldFire, newFire, oldFire), "dispatched before a replacement");
        check(!AlarmSlot.current(oldFire, 0, oldFire), "dispatched before the alarm was cleared");
        // The intent's extras were already updated to the replacement when the old alarm went off.
        check(!AlarmSlot.current(newFire, newFire, oldFire), "replacement's time delivered early");
        check(AlarmSlot.current(newFire, newFire, newFire - AlarmSlot.EARLY_FIRE_MS), "edge of early delivery");
        check(!AlarmSlot.current(newFire, newFire, newFire - AlarmSlot.EARLY_FIRE_MS - 1), "past the edge");
    }

    static void legacyFireRings() {
        check(AlarmSlot.current(0, AlarmSlot.fireAt(T), T), "armed by an earlier version");
        check(AlarmSlot.current(0, 0, T), "earlier version, nothing saved");
    }

    public static void main(String[] args) {
        TestKit k = new TestKit("AlarmSlotTest");
        k.run("earlier live occurrence is armed", AlarmSlotTest::earlierLiveOccurrenceIsArmed);
        k.run("phone updates keep a watch-only snooze", AlarmSlotTest::phoneUpdateKeepsTheSnooze);
        k.run("past occurrences are not armed", AlarmSlotTest::pastOccurrencesAreNotArmed);
        k.run("stale fire is dropped", AlarmSlotTest::staleFireIsDropped);
        k.run("fire armed by an earlier version rings", AlarmSlotTest::legacyFireRings);
        System.exit(k.finish());
    }
}
