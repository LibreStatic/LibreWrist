package test.deskclock.sim;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.provider.Settings;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Scheduling and notification logic shared by the activity and the receiver. */
final class Sim {
    static final String TAG = "ClockSim";
    static final String CHANNEL = "ringing";
    static final int NOTIF_ID = 42;
    static final String NOTIF_TAG = "alarm";

    static final String ACTION_BEDTIME = "com.android.deskclock.SLEEP_ALARM_NOTIFICATION";
    static final int RC_BEDTIME = 8;
    static final String ACTION_SHOW = "test.deskclock.sim.SHOW";
    static final String ACTION_RING = "test.deskclock.sim.RING";
    static final String ACTION_REMIND = "test.deskclock.sim.REMIND";
    static final String ACTION_DISMISS = "test.deskclock.sim.DISMISS";
    static final String ACTION_SNOOZE = "test.deskclock.sim.SNOOZE";

    static final int RC_SHOW = 1, RC_RING = 2, RC_REMIND1 = 3, RC_REMIND2 = 4, RC_FSI = 5,
            RC_DISMISS = 6, RC_SNOOZE = 7;

    static final long SNOOZE_MS = 120_000L;
    /** Where Xiaomi's Clock keeps the real next alarm time (its pre-alerts are earlier alarm clocks). */
    static final String NEXT_ALARM_KEY = "next_alarm_clock_long";

    private Sim() {}

    static void log(String msg) {
        Log.i(TAG, msg);
    }

    private static PendingIntent receiverPi(Context c, int rc, String action, long t) {
        Intent i = new Intent(action).setComponent(new ComponentName(c, SimReceiver.class));
        i.putExtra("T", t);
        return PendingIntent.getBroadcast(c, rc, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent showPi(Context c) {
        Intent i = new Intent(ACTION_SHOW).setComponent(new ComponentName(c, MainActivity.class));
        return PendingIntent.getActivity(c, RC_SHOW, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static void schedule(Context c, long delayS, long lead1S, long lead2S) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        long now = System.currentTimeMillis();
        long t = now + delayS * 1000L;
        long l1 = t - lead1S * 1000L;
        long l2 = t - lead2S * 1000L;
        cancelAll(c);
        am.setAlarmClock(new AlarmManager.AlarmClockInfo(t, showPi(c)),
                receiverPi(c, RC_RING, ACTION_RING, t));
        // Like Xiaomi's Clock, the pre-alerts are alarm clocks too, so getNextAlarmClock()
        // reports T - lead1, then T - lead2, before the real alarm.
        if (lead1S > 0 && l1 > now) {
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(l1, showPi(c)),
                    receiverPi(c, RC_REMIND1, ACTION_REMIND, t));
        }
        if (lead2S > 0 && l2 > now) {
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(l2, showPi(c)),
                    receiverPi(c, RC_REMIND2, ACTION_REMIND, t));
        }
        putNextAlarm(c, t);
        log("scheduled T=" + t + " lead1=" + l1 + " lead2=" + l2 + " now=" + now);
    }

    static void bedtime(Context c, long delayS, boolean only) {
        long at = System.currentTimeMillis() + delayS * 1000L;
        if (only) {
            cancelAll(c);
        } else {
            // Keep the original 23:45 -> 07:30 gap even in a short emulator run.
            schedule(c, delayS + 27900, 3600, 900);
        }
        c.getSystemService(AlarmManager.class).setAlarmClock(
                new AlarmManager.AlarmClockInfo(at, showPi(c)),
                receiverPi(c, RC_BEDTIME, ACTION_BEDTIME, at));
        log("silent bedtime at=" + at + " only=" + only);
    }

    static void cancelAll(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        am.cancel(receiverPi(c, RC_BEDTIME, ACTION_BEDTIME, 0));
        am.cancel(receiverPi(c, RC_RING, ACTION_RING, 0));
        am.cancel(receiverPi(c, RC_REMIND1, ACTION_REMIND, 0));
        am.cancel(receiverPi(c, RC_REMIND2, ACTION_REMIND, 0));
        c.getSystemService(NotificationManager.class).cancel(NOTIF_TAG, NOTIF_ID);
        putNextAlarm(c, 0);
    }

    /** Settings.Global next_alarm_clock_long, as Xiaomi's Clock writes it (needs WRITE_SECURE_SETTINGS). */
    static void putNextAlarm(Context c, long t) {
        try {
            Settings.Global.putLong(c.getContentResolver(), NEXT_ALARM_KEY, t);
            log(NEXT_ALARM_KEY + "=" + t);
        } catch (SecurityException e) {
            log(NEXT_ALARM_KEY + " not written: pm grant " + c.getPackageName()
                    + " android.permission.WRITE_SECURE_SETTINGS");
        }
    }

    private static void ensureChannel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Alarms",
                    NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(ch);
        }
    }

    private static Notification.Builder base(Context c, String text, long t) {
        ensureChannel(c);
        Intent fsi = new Intent(c, RingActivity.class).putExtra("T", t)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent fsiPi = PendingIntent.getActivity(c, RC_FSI, fsi,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Icon icon = Icon.createWithResource(c, android.R.drawable.ic_lock_idle_alarm);
        return new Notification.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Clock")
                .setContentText(text)
                .setCategory(Notification.CATEGORY_ALARM)
                .setOngoing(true)
                .setContentIntent(showPi(c))
                .setFullScreenIntent(fsiPi, true)
                .addAction(new Notification.Action.Builder(icon, "Snooze",
                        receiverPi(c, RC_SNOOZE, ACTION_SNOOZE, t)).build())
                .addAction(new Notification.Action.Builder(icon, "Dismiss",
                        receiverPi(c, RC_DISMISS, ACTION_DISMISS, t)).build());
    }

    /** "Upcoming alarm" reminder: same id/tag as the ringing one, carries every ringing marker. */
    static void postReminder(Context c, long t) {
        String hhmm = new SimpleDateFormat("HH:mm", Locale.US).format(new Date(t));
        Notification n = base(c, "Upcoming alarm " + hhmm, t).build();
        c.getSystemService(NotificationManager.class).notify(NOTIF_TAG, NOTIF_ID, n);
        log("reminder posted at=" + System.currentTimeMillis() + " T=" + t);
    }

    static void postRinging(Context c, long t) {
        Notification n = base(c, "Alarm ringing", t).build();
        n.flags |= Notification.FLAG_INSISTENT;
        c.getSystemService(NotificationManager.class).notify(NOTIF_TAG, NOTIF_ID, n);
        log("ringing posted at=" + System.currentTimeMillis() + " T=" + t);
    }

    static void dismiss(Context c) {
        c.getSystemService(NotificationManager.class).cancel(NOTIF_TAG, NOTIF_ID);
        putNextAlarm(c, 0);
        log("dismissed at=" + System.currentTimeMillis());
    }

    static void snooze(Context c) {
        c.getSystemService(NotificationManager.class).cancel(NOTIF_TAG, NOTIF_ID);
        AlarmManager am = c.getSystemService(AlarmManager.class);
        long t = System.currentTimeMillis() + SNOOZE_MS;
        am.setAlarmClock(new AlarmManager.AlarmClockInfo(t, showPi(c)),
                receiverPi(c, RC_RING, ACTION_RING, t));
        putNextAlarm(c, t);
        log("snoozed at=" + System.currentTimeMillis() + " T=" + t);
    }
}
