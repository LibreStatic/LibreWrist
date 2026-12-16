package shminterop.shmbridge.watch;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.util.Log;

/**
 * The watch's do-not-disturb (interruption filter) mirrored with the phone, {@code dnd/state}
 * {@code {"on":<bool>}}: Wear OS bedtime mode is the same filter, so a phone in DND (or in its
 * bedtime schedule) turns the watch's DND on and a bedtime switched on at the watch turns the
 * phone's off/on.
 *
 * <p>Only the interruption filter is mirrored: the other bedtime switches (always-on display off,
 * tilt to wake off) have no public API and are left to the watch. Setting the filter needs
 * notification policy access, which this package has through {@link SamsungAlarmListener} (an
 * enabled notification listener is policy access); a refusal is logged and never crashes.</p>
 *
 * <p>Echo: {@link #last} is the last state sent or applied; the change broadcast that follows an
 * apply reads the same state and is not sent back.</p>
 */
final class DndSync {

    private static Boolean last;
    private static BroadcastReceiver rx;

    private DndSync() {}

    /** The watch's DND state (any filter other than ALL). */
    static boolean on(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        return nm != null && nm.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL;
    }

    /** Sends {@code dnd/state} when the state differs from the last one sent or applied
     *  ({@code force} after a hello: the phone may have missed a change). */
    static synchronized void send(Context c, BridgeHub hub, boolean force) {
        boolean on = on(c);
        if (!force && last != null && last.booleanValue() == on) return;
        last = on;
        hub.send("dnd/state", BridgeHub.obj("on", on));
        Log.i(BridgeHub.TAG, "dnd/state on=" + on);
    }

    /** {@code dnd/state} from the phone: sets the watch's interruption filter (PRIORITY on, ALL off). */
    static synchronized void apply(Context c, boolean on) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        int f = on ? NotificationManager.INTERRUPTION_FILTER_PRIORITY
                : NotificationManager.INTERRUPTION_FILTER_ALL;
        try {
            if (nm.getCurrentInterruptionFilter() == f) {
                last = on;
                return;
            }
            last = on;  // the change broadcast that follows must not echo the state back
            nm.setInterruptionFilter(f);
            Log.i(BridgeHub.TAG, "dnd applied on=" + on);
        } catch (Exception e) {
            Log.w(BridgeHub.TAG, "dnd apply failed: " + e.getClass().getSimpleName());
        }
    }

    /** Registers the change receiver once (from {@link BridgeHub}): a local DND change goes to the phone. */
    static synchronized void watch(final Context c, final BridgeHub hub) {
        if (rx != null) return;
        rx = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent i) {
                send(c, hub, false);
            }
        };
        IntentFilter f = new IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED);
        else c.registerReceiver(rx, f);
    }
}
