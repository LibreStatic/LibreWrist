package test.deskclock.sim;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;

/**
 * adb shell am start -n com.android.deskclock/test.deskclock.sim.MainActivity --el delay_s 300 --el lead1_s 240
 * --el lead2_s 180 (all optional); --ez xiaomi true posts the notifications as Xiaomi's Clock does;
 * --el other_s 60 only adds an alarm clock without an owner; --ez cancel true cancels everything.
 */
public final class MainActivity extends Activity {
    private TextView tv;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        tv = new TextView(this);
        tv.setTextSize(20);
        setContentView(tv);
        tv.setText(handle(getIntent()));
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        tv.setText(handle(i));
    }

    private String handle(Intent i) {
        if (Sim.ACTION_SHOW.equals(i.getAction())) return "Clock Sim (show intent)";
        long other = i.getLongExtra("other_s", 0);
        if (other > 0) {
            Sim.otherApp(this, other);
            return "Another alarm clock in " + other + " s";
        }
        Sim.setXiaomi(this, i.getBooleanExtra("xiaomi", false), i.getStringExtra("dismiss"),
                i.getStringExtra("snooze"));
        if (i.getBooleanExtra("cancel", false)) {
            Sim.cancelAll(this);
            Sim.log("cancelled everything");
            return "Cancelled";
        }
        long bedtime = i.getLongExtra("bedtime_s", 0);
        if (bedtime > 0) {
            boolean only = i.getBooleanExtra("bedtime_only", false);
            Sim.bedtime(this, bedtime, only);
            return "Silent bedtime in " + bedtime + " s" + (only ? " only" : ", alarm 7 h 45 min later");
        }
        long delay = i.getLongExtra("delay_s", 300);
        long l1 = i.getLongExtra("lead1_s", 240);
        long l2 = i.getLongExtra("lead2_s", 180);
        Sim.schedule(this, delay, l1, l2);
        return "Scheduled: alarm in " + delay + " s, reminders " + l1 + " s and " + l2
                + " s before";
    }
}
