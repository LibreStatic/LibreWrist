package shminterop.hc;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

/** Health Connect only lets an app hold health permissions if it has a screen that explains their use. */
public final class HealthPermissionUsageActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        setTheme(android.R.style.Theme_DeviceDefault_Dialog);
        super.onCreate(state);
        setTitle("Health Connect");
        TextView text = new TextView(this);
        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        text.setPadding(pad, pad, pad, pad);
        text.setText("Health Monitor writes the blood pressure readings from your watch to Health Connect. "
                + "It reads nothing from Health Connect. Apps you allow there can read these readings.");
        setContentView(text);
    }
}
