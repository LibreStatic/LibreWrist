package test.deskclock.sim;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public final class RingActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView tv = new TextView(this);
        tv.setTextSize(32);
        tv.setText("ringing");
        setContentView(tv);
        Sim.log("full-screen activity shown at=" + System.currentTimeMillis());
    }
}
