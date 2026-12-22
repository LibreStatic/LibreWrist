package shminterop.shmbridge.common;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

/** Host tests of {@link AlarmSlot}. */
public final class AlarmSlotTest {

    static final long MIN = 60_000L, H = 60 * MIN;
    static final long T = 1_800_000_000_000L;
    static final long G = AlarmSlot.GRACE_MS;

    static void phoneUpdateReplacesOnlyItsOccurrence() {
        // The snooze has its own slot, so phoneSlot never sees it: every case below leaves it alone.
        long now = T - H;
        eq(T + 24 * H, AlarmSlot.phoneSlot(T, T + 24 * H, now), "phone alarm moved to tomorrow");
        eq(0L, AlarmSlot.phoneSlot(T, 0, now), "phone alarm cleared");
        eq(now + 5 * MIN, AlarmSlot.phoneSlot(T, now + 5 * MIN, now), "phone alarm moved earlier");
        eq(T, AlarmSlot.phoneSlot(0, T, now), "first phone alarm");
        eq(0L, AlarmSlot.phoneSlot(0, 0, now), "still none");
    }

    static void overdueOccurrencesStayUntilConsumed() {
        // Reaching the fire time is not delivery: an unchanged time keeps its occurrence while due.
        long due = T - MIN;
        eq(due, AlarmSlot.phoneSlot(due, due, T), "unchanged due phone alarm kept");
        // New phone times already past on the watch are not kept.
        eq(0L, AlarmSlot.phoneSlot(T + H, due, T), "new time already past");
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

    static void fireNeedsItsOccurrence() {
        long t2 = T + 30 * MIN, oldFire = AlarmSlot.fireAt(T), newFire = AlarmSlot.fireAt(t2);
        check(AlarmSlot.current(oldFire, T, 0, oldFire), "fire for the saved phone occurrence");
        check(AlarmSlot.current(oldFire, 0, T, oldFire), "fire for the saved snooze");
        check(AlarmSlot.current(oldFire, T, 0, oldFire + 10 * MIN), "late delivery");
        check(AlarmSlot.current(oldFire, t2, T, oldFire), "phone time changed, the snooze is still saved");
        check(!AlarmSlot.current(oldFire, t2, 0, oldFire), "dispatched before a replacement");
        check(!AlarmSlot.current(oldFire, 0, 0, oldFire), "dispatched before the alarm was cleared");
        check(!AlarmSlot.current(oldFire, 0, 0, oldFire + 1), "second delivery after the first was consumed");
        // The intent's extras were already updated to the replacement when the old alarm went off.
        check(!AlarmSlot.current(newFire, t2, 0, oldFire), "replacement's time delivered early");
        check(AlarmSlot.current(newFire, t2, 0, newFire - AlarmSlot.EARLY_FIRE_MS), "edge of early delivery");
        check(!AlarmSlot.current(newFire, t2, 0, newFire - AlarmSlot.EARLY_FIRE_MS - 1), "past the edge");
    }

    static void legacyFireRings() {
        check(AlarmSlot.current(0, T, 0, T), "armed by an earlier version");
        check(AlarmSlot.current(0, 0, 0, T), "earlier version, nothing saved");
    }

    static void legacySnoozeKeptOnUpgrade() {
        long now = T - 5 * MIN, snoozeMs = 10 * MIN;
        check(AlarmSlot.maybeLegacySnooze(T, now, snoozeMs), "within a snooze of now");
        check(AlarmSlot.maybeLegacySnooze(now + snoozeMs, now, snoozeMs), "edge");
        check(!AlarmSlot.maybeLegacySnooze(now + snoozeMs + 1, now, snoozeMs), "too far to be a snooze");
        check(!AlarmSlot.maybeLegacySnooze(T, T + G, snoozeMs), "fire time passed");
        check(!AlarmSlot.maybeLegacySnooze(0, now, snoozeMs), "unset");
    }

    static void legacyCopySettledByTheFirstPhoneUpdate() {
        // The phone resends its current alarm on the reconnect hello after the upgrade.
        check(!AlarmSlot.keepLegacyCopy(T, T), "same time: it was the phone's alarm");
        check(AlarmSlot.keepLegacyCopy(T, T + 24 * H), "phone alarm elsewhere: a watch snooze");
        check(AlarmSlot.keepLegacyCopy(T, 0), "no phone alarm: a watch snooze");
        check(!AlarmSlot.keepLegacyCopy(0, T), "no copy");
    }

    public static void main(String[] args) {
        TestKit k = new TestKit("AlarmSlotTest");
        k.run("phone updates replace only the phone's occurrence", AlarmSlotTest::phoneUpdateReplacesOnlyItsOccurrence);
        k.run("overdue occurrences stay until consumed", AlarmSlotTest::overdueOccurrencesStayUntilConsumed);
        k.run("re-arm drops only stale occurrences", AlarmSlotTest::reArmDropsOnlyStaleOccurrences);
        k.run("a fire needs its saved occurrence", AlarmSlotTest::fireNeedsItsOccurrence);
        k.run("fire armed by an earlier version rings", AlarmSlotTest::legacyFireRings);
        k.run("a possible 1.18 snooze is kept on upgrade", AlarmSlotTest::legacySnoozeKeptOnUpgrade);
        k.run("the first phone update settles a 1.18 copy", AlarmSlotTest::legacyCopySettledByTheFirstPhoneUpdate);
        System.exit(k.finish());
    }
}
