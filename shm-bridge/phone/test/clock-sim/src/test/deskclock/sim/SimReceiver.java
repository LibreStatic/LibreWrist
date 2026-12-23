package test.deskclock.sim;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class SimReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        String a = i.getAction();
        long t = i.getLongExtra("T", 0L);
        if (Sim.ACTION_BEDTIME.equals(a)) Sim.log("silent bedtime fired at=" + t);
        else if (Sim.ACTION_OTHER.equals(a)) Sim.log("other alarm clock fired at=" + t);
        else if (Sim.ACTION_REMIND.equals(a)) Sim.postReminder(c, t);
        else if (Sim.ACTION_RING.equals(a)) Sim.postRinging(c, t);
        else if (Sim.ACTION_DISMISS.equals(a)) Sim.dismiss(c);
        else if (Sim.ACTION_SNOOZE.equals(a)) Sim.snooze(c);
    }
}
