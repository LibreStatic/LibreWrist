package shminterop.shmbridge.phone;

import static shminterop.shmbridge.common.TestKit.eq;

import shminterop.shmbridge.common.TestKit;

/** Host tests of {@link ClockRing}. */
public final class ClockRingTest {

    static final String XIAOMI = "com.android.deskclock", GOOGLE = "com.google.android.deskclock";
    static final String ALARM = "channel_id_deskclock_alarm";

    static boolean rings(String pkg, String category, String channel, boolean fsi, boolean ongoing, CharSequence... actions) {
        return ClockRing.isAlarm(pkg, XIAOMI, category, channel)
                && ClockRing.rings(fsi, false, ongoing, ClockRing.action(pkg, channel, actions, true) >= 0);
    }

    /** The notifications of Xiaomi Clock 18.33.0 on HyperOS 4, as reported in #57. */
    static void xiaomiNotifications() {
        eq(true, rings(XIAOMI, null, ALARM, true, true, "关闭闹钟", "稍后提醒"), "ring");
        eq(false, rings(XIAOMI, null, ALARM, false, false, "关闭闹钟"), "pre-alarm reminder");
        eq(false, rings(XIAOMI, null, "channel_id_deskclock_snooze", false, true), "snooze countdown");
        eq(false, rings(XIAOMI, null, "channel_id_deskclock_snooze", true, true, "稍后提醒"), "snooze channel");
        eq(false, rings(XIAOMI, null, "channel_id_deskclock_sleep", true, true, "稍后提醒"), "Bedtime channel");
    }

    static void channelCountsOnlyForXiaomi() {
        eq(false, rings(GOOGLE, null, ALARM, true, true, "Snooze"), "another Clock app");
        eq(false, rings("com.example.app", null, ALARM, true, true, "Snooze"), "not a Clock app");
        eq(false, rings(XIAOMI, null, null, true, true, "Snooze"), "no channel");
        eq(false, rings(XIAOMI, "call", ALARM, true, true, "Snooze"), "another category");
    }

    static void categoryAlarmAsBefore() {
        eq(true, rings(GOOGLE, "alarm", "Firing", true, true, "Snooze", "Stop"), "full-screen ring");
        eq(true, rings(GOOGLE, "alarm", "Firing", false, true, "Snooze", "Stop"), "ongoing with snooze");
        eq(false, rings(GOOGLE, "alarm", "Upcoming", false, true, "Dismiss"), "ongoing reminder");
        eq(false, rings(GOOGLE, "alarm", "Upcoming", false, false, "Snooze"), "not ongoing");
        eq(false, rings("com.example.app", "alarm", "Firing", true, true, "Snooze"), "not a Clock app");
        eq(true, rings(XIAOMI, "alarm", "other", true, true), "a Clock with that package and the category");
        eq(true, ClockRing.rings(false, true, false, false), "insistent");
    }

    static void actionTitles() {
        String[][] pairs = {{"Snooze", "Turn off"}, {"Snooze", "Dismiss"}, {"Posponer", "Descartar"},
                {"稍后提醒", "关闭闹钟"}, {"稍後提醒", "關閉鬧鐘"}, {"貪睡", "停止"},
                {"Schlummern", "Ausschalten"}, {"スヌーズ", "オフ"}, {"スヌーズ", "停止"},
                {"다시 알림", "끄기"}, {"다시 알림", "해제"}};
        for (String[] p : pairs) {
            CharSequence[] a = {p[1], null, p[0]};
            eq(2, ClockRing.find(a, ClockRing.SNOOZE), "snooze " + p[0]);
            eq(0, ClockRing.find(a, ClockRing.DISMISS), "dismiss " + p[1]);
            eq(-1, ClockRing.find(new CharSequence[]{p[0]}, ClockRing.DISMISS), p[0] + " is not dismiss");
        }
    }

    static void actions(String pkg, String channel, int dismiss, int snooze, CharSequence... titles) {
        String what = java.util.Arrays.toString(titles);
        eq(dismiss, ClockRing.action(pkg, channel, titles, false), "dismiss " + what);
        eq(snooze, ClockRing.action(pkg, channel, titles, true), "snooze " + what);
    }

    /** Xiaomi's ring carries Dismiss and then Snooze in every language. */
    static void xiaomiActionsByPosition() {
        actions(XIAOMI, ALARM, 0, 1, "关闭闹钟", "稍后提醒");
        actions(XIAOMI, ALARM, 0, 1, "Arrêter", "Reporter");    // neither title is known
        actions(XIAOMI, ALARM, 0, 1, "Parar", "Adiar");         // only Dismiss is
        actions(XIAOMI, ALARM, 0, 1, "Stäng av", "Snooze");     // only Snooze is
        actions(XIAOMI, ALARM, 0, 1, null, null);
        eq(true, rings(XIAOMI, null, ALARM, true, true, "Arrêter", "Reporter"), "ring in another language");
    }

    /** A known title wins over the position, and the other action is then the one left. */
    static void xiaomiTitlesFirst() {
        actions(XIAOMI, ALARM, 1, 0, "Snooze", "Dismiss");
        actions(XIAOMI, ALARM, 1, 0, "Adiar", "Parar");
        actions(XIAOMI, ALARM, 1, 0, "Snooze", "Stäng av");
    }

    static void positionOnlyForXiaomisRing() {
        actions(XIAOMI, ALARM, -1, -1, "Arrêter");              // the reminder's only action
        actions(XIAOMI, ALARM, 0, -1, "关闭闹钟");
        actions(XIAOMI, ALARM, -1, -1);
        actions(XIAOMI, ALARM, -1, -1, "a", "b", "c");
        actions(XIAOMI, "Firing", -1, -1, "Arrêter", "Reporter");
        actions(XIAOMI, null, -1, -1, "Arrêter", "Reporter");
        actions(GOOGLE, ALARM, -1, -1, "Arrêter", "Reporter");
        actions(GOOGLE, "Firing", 1, 0, "Snooze", "Stop");
    }

    public static void main(String[] args) {
        TestKit k = new TestKit("ClockRingTest");
        k.run("Xiaomi Clock notifications", ClockRingTest::xiaomiNotifications);
        k.run("the alarm channel counts only for Xiaomi", ClockRingTest::channelCountsOnlyForXiaomi);
        k.run("category alarm as before", ClockRingTest::categoryAlarmAsBefore);
        k.run("snooze and dismiss titles", ClockRingTest::actionTitles);
        k.run("Xiaomi's actions in other languages", ClockRingTest::xiaomiActionsByPosition);
        k.run("known titles before the position", ClockRingTest::xiaomiTitlesFirst);
        k.run("the position counts only for Xiaomi's ring", ClockRingTest::positionOnlyForXiaomisRing);
        System.exit(k.finish());
    }
}
