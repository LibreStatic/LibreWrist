package shminterop.shmbridge.phone;

import java.util.regex.Pattern;

/**
 * Which notifications are a Clock app's ringing alarm, free of Android (tested on the host JVM).
 * {@code NotifCodec} reads the fields from the notification. The time check comes after this one
 * ({@code CommsHub#ringAllowed}): some reminders carry the same signals as the ring.
 */
final class ClockRing {

    /** Xiaomi's Clock. AOSP's Clock has the same package, but neither these channels nor its setting. */
    static final String XIAOMI_CLOCK = "com.android.deskclock";
    /**
     * Channel of the ring and of the "upcoming alarm" reminder in Xiaomi's Clock (HyperOS 4), which
     * sets no category on any of its notifications. The snooze countdown reuses the ring's id on
     * {@code channel_id_deskclock_snooze} and Bedtime is on {@code channel_id_deskclock_sleep}:
     * neither is an alarm that rings.
     */
    static final String XIAOMI_ALARM_CHANNEL = "channel_id_deskclock_alarm";
    /** {@code Notification.CATEGORY_ALARM}. */
    static final String CATEGORY_ALARM = "alarm";

    static final Pattern SNOOZE = Pattern.compile(
            "snooze|pospon|repetir|aplazar|dormir|sp[aä]ter|schlummern|r[eé]p[eé]ter|rinvia"
                    + "|贪睡|稍后|再响|貪睡|稍後|再響|スヌーズ|다시 알림",
            Pattern.CASE_INSENSITIVE);
    static final Pattern DISMISS = Pattern.compile(
            "dismiss|turn off|descart|detener|stop|apagar|parar|desactivar|cerrar|close|ignorar|ausschalten"
                    + "|关闭|關閉|停止|オフ|끄기|해제",
            Pattern.CASE_INSENSITIVE);

    private ClockRing() {}

    static boolean isClockPackage(String pkg, String clockPkg) {
        if (pkg == null) return false;
        if (pkg.equals(clockPkg)) return true;
        return pkg.contains("deskclock") || pkg.endsWith(".clock") || pkg.contains(".clockpackage");
    }

    /** An alarm notification of a Clock app: ringing, or a reminder about an alarm. */
    static boolean isAlarm(String pkg, String clockPkg, String category, String channel) {
        if (!isClockPackage(pkg, clockPkg)) return false;
        return CATEGORY_ALARM.equals(category) || category == null && isXiaomiAlarm(pkg, channel);
    }

    private static boolean isXiaomiAlarm(String pkg, String channel) {
        return XIAOMI_CLOCK.equals(pkg) && XIAOMI_ALARM_CHANNEL.equals(channel);
    }

    /**
     * Whether an alarm notification ({@link #isAlarm}) has the signals of a ring: a full-screen
     * intent or the insistent flag, or ongoing with a snooze action. Ongoing alone is not enough:
     * the "upcoming alarm" reminder (and the "snoozed" entry) of some Clock apps is ongoing too.
     */
    static boolean rings(boolean fullScreen, boolean insistent, boolean ongoing, boolean snoozeAction) {
        return fullScreen || insistent || ongoing && snoozeAction;
    }

    /**
     * Index of the Snooze or Dismiss action of an alarm notification, -1 if none. The title decides;
     * Xiaomi's Clock has more languages (over 80) than the patterns, but its ring always carries two
     * actions, Dismiss and then Snooze, so there the position tells what the titles do not. Its
     * reminder has a single action, which only the title can name.
     */
    static int action(String pkg, String channel, CharSequence[] titles, boolean snooze) {
        int i = find(titles, snooze ? SNOOZE : DISMISS);
        if (i >= 0 || titles.length != 2 || !isXiaomiAlarm(pkg, channel)) return i;
        int other = find(titles, snooze ? DISMISS : SNOOZE);
        if (other >= 0) return 1 - other;
        return snooze ? 1 : 0;
    }

    /** Index of the first title that {@code p} finds, -1 if none; a title may be null. */
    static int find(CharSequence[] titles, Pattern p) {
        for (int i = 0; i < titles.length; i++) {
            if (titles[i] != null && p.matcher(titles[i]).find()) return i;
        }
        return -1;
    }
}
