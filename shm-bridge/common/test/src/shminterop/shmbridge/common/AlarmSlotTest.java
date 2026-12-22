package shminterop.shmbridge.common;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

/** Host tests of {@link AlarmSlot}. */
public final class AlarmSlotTest {

    static final long MIN = 60_000L, H = 60 * MIN;
    static final long T = 1_800_000_000_000L;
    static final long G = AlarmSlot.GRACE_MS;

    static void earlierOccurrenceIsArmed() {
        long snooze = T - H + 10 * MIN;
        eq(snooze, AlarmSlot.next(T, snooze), "snooze before the phone alarm");
        eq(T, AlarmSlot.next(T, T + 10 * MIN), "phone alarm before the snooze");
        eq(T, AlarmSlot.next(T, 0), "phone alarm only");
        eq(snooze, AlarmSlot.next(0, snooze), "snooze only");
        eq(0L, AlarmSlot.next(0, 0), "nothing");
    }

    static void phoneUpdateKeepsTheSnooze() {
        // A watch-only ring was snoozed to S; the phone then moves its own alarm. Each
        // update replaces only the phone's occurrence, so S stays armed while it is the earlier one.
        long now = T - H, s = now + 10 * MIN;
        eq(s, AlarmSlot.next(T + 24 * H, s), "phone alarm moved to tomorrow");
        eq(s, AlarmSlot.next(0, s), "phone alarm cleared");
        eq(now + 5 * MIN, AlarmSlot.next(now + 5 * MIN, s), "phone alarm moved before the snooze");
        eq(s, AlarmSlot.next(0, s), "phone alarm fired and cleared: the snooze is next");
    }

    static void overdueOccurrencesStayUntilConsumed() {
        // Reaching the fire time is not delivery: an overdue occurrence is still the one to arm.
        long s = T - MIN;
        eq(s, AlarmSlot.next(T + H, s), "due snooze kept while a later phone alarm arrives");
        eq(s, AlarmSlot.next(0, s), "due snooze kept when the phone alarm is cleared");
        // The earlier phone fallback fired late, after the snooze was due: the snooze is next.
        eq(s, AlarmSlot.next(0, s), "snooze armed after the earlier fire is consumed");
        // New phone times already past on the watch are not kept.
        check(AlarmSlot.live(T, T + G - 1), "fire time still ahead");
        check(!AlarmSlot.live(T, T + G), "fire time reached");
        check(!AlarmSlot.live(0, T), "unset");
    }

    static void reArmDropsOnlyStaleOccurrences() {
        long fire = AlarmSlot.fireAt(T);
        check(!AlarmSlot.stale(T, fire), "just due");
        check(!AlarmSlot.stale(T, fire + AlarmSlot.STALE_MS - 1), "inside the window");
        check(AlarmSlot.stale(T, fire + AlarmSlot.STALE_MS), "window passed");
        check(!AlarmSlot.stale(0, fire + H), "unset");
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
        k.run("earlier occurrence is armed", AlarmSlotTest::earlierOccurrenceIsArmed);
        k.run("phone updates keep a watch-only snooze", AlarmSlotTest::phoneUpdateKeepsTheSnooze);
        k.run("overdue occurrences stay until consumed", AlarmSlotTest::overdueOccurrencesStayUntilConsumed);
        k.run("re-arm drops only stale occurrences", AlarmSlotTest::reArmDropsOnlyStaleOccurrences);
        k.run("stale fire is dropped", AlarmSlotTest::staleFireIsDropped);
        k.run("fire armed by an earlier version rings", AlarmSlotTest::legacyFireRings);
        System.exit(k.finish());
    }
}
