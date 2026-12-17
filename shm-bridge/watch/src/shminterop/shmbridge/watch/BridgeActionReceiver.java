package shminterop.shmbridge.watch;

import android.app.Notification;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.List;

/**
 * Receiver for the actions of the mirrored notifications (watch → phone) and for the
 * channel's debug hooks.
 *
 * <p>In the manifest it is exported but protected with {@code android.permission.DUMP}:
 * only the shell (adb) and the app itself (its PendingIntents) can send it broadcasts.</p>
 *
 * <pre>
 * # send a frame to the phone
 * adb shell am broadcast -n shminterop.shmbridge.watch/.BridgeActionReceiver \
 *     -a shminterop.shmbridge.DEBUG_SEND --es path /__bridge__/notif/dismiss --es json '{"id":"x"}'
 * # inject a frame as if it came from the phone
 * adb shell am broadcast -n shminterop.shmbridge.watch/.BridgeActionReceiver \
 *     -a shminterop.shmbridge.DEBUG_RECV --es path /__bridge__/notif/post --es json '{...}'
 * # simulate "outgoing call handed over to the phone" (notice on the watch + call/pulled to the phone)
 * adb shell am broadcast -n shminterop.shmbridge.watch/.BridgeActionReceiver \
 *     -a shminterop.shmbridge.DEBUG_SEND --es path local/call-pulled
 * # log the health collector state (adb logcat -s SHMBridgeComms)
 * adb shell am broadcast -n shminterop.shmbridge.watch/.BridgeActionReceiver \
 *     -a shminterop.shmbridge.DEBUG_HEALTH
 * # ...and also seal what can be sealed, write the outbox and send pending right now
 * adb shell am broadcast -n shminterop.shmbridge.watch/.BridgeActionReceiver \
 *     -a shminterop.shmbridge.DEBUG_HEALTH --ez now true
 * # feed simulated sensor readings into the running collector (any subset; event time = now)
 * adb shell am broadcast -n shminterop.shmbridge.watch/.BridgeActionReceiver \
 *     -a shminterop.shmbridge.DEBUG_HEALTH_SIM --el steps 1234 --ei wrist 1 --ei hr 62
 * # write deterministic synthetic epochs to the outbox as normal batches and send them
 * adb shell am broadcast -n shminterop.shmbridge.watch/.BridgeActionReceiver \
 *     -a shminterop.shmbridge.DEBUG_HEALTH_SYNTH --el start 29600000 --ei minutes 480 --es profile night
 * </pre>
 */
public class BridgeActionReceiver extends BroadcastReceiver {

    static final String PKG = "shminterop.shmbridge.watch";
    static final String ACTION_NOTIF_ACTION = PKG + ".NOTIF_ACTION";
    static final String ACTION_NOTIF_DISMISS = PKG + ".NOTIF_DISMISS";
    static final String ACTION_NOTIF_OPEN = PKG + ".NOTIF_OPEN";
    static final String ACTION_CALL_ANSWER = PKG + ".CALL_ANSWER";
    static final String ACTION_CALL_REJECT = PKG + ".CALL_REJECT";
    public static final String ACTION_DEBUG_SEND = "shminterop.shmbridge.DEBUG_SEND";
    public static final String ACTION_DEBUG_RECV = "shminterop.shmbridge.DEBUG_RECV";
    /** Logs the health collector state (mode, pending batches, last seal); counts only. */
    public static final String ACTION_DEBUG_HEALTH = "shminterop.shmbridge.DEBUG_HEALTH";
    /** Feeds simulated sensor readings into the running health collector; event time = now. */
    public static final String ACTION_DEBUG_HEALTH_SIM = "shminterop.shmbridge.DEBUG_HEALTH_SIM";
    /** Writes deterministic synthetic epochs to the health outbox and sends pending batches. */
    public static final String ACTION_DEBUG_HEALTH_SYNTH = "shminterop.shmbridge.DEBUG_HEALTH_SYNTH";

    static final String EXTRA_ID = "br_id";
    static final String EXTRA_INDEX = "br_i";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (action == null) return;
        Context c = context.getApplicationContext();
        BridgeHub hub = BridgeHub.get(c);
        String id = intent.getStringExtra(EXTRA_ID);
        int idx = intent.getIntExtra(EXTRA_INDEX, -1);
        switch (action) {
            case ACTION_NOTIF_ACTION: {
                if (id == null) return;
                Bundle res = RemoteInput.getResultsFromIntent(intent);
                CharSequence text = res == null ? null : res.getCharSequence(BridgeNotifier.REPLY_KEY);
                if (text != null) {
                    hub.send("notif/reply", BridgeHub.obj("id", id, "i", idx, "text", text.toString()));
                    Log.i(BridgeHub.TAG, "respuesta id=" + id + " i=" + idx + " len=" + text.length());
                    markReplied(c, id, text);
                } else {
                    hub.send("notif/action", BridgeHub.obj("id", id, "i", idx));
                    Log.i(BridgeHub.TAG, "action id=" + id + " i=" + idx);
                }
                break;
            }
            case ACTION_NOTIF_DISMISS:
                if (id == null) return;
                if (BridgeNotifier.wasRemovedByPhone(id)) {
                    Log.i(BridgeHub.TAG, "dismissal of id=" + id + " originated on the phone: not sent back");
                    return;
                }
                hub.send("notif/dismiss", BridgeHub.obj("id", id));
                break;
            case ACTION_NOTIF_OPEN:
                if (id == null) return;
                hub.send("notif/open", BridgeHub.obj("id", id));
                break;
            case ACTION_CALL_ANSWER:
                CallMirror.cancel(c);
                // Through local HFP first: this way the phone moves the audio to the watch.
                if (!CallMirror.actLocal(c, true)) hub.send("call/answer", "{}");
                break;
            case ACTION_CALL_REJECT:
                CallMirror.cancel(c);
                if (!CallMirror.actLocal(c, false)) hub.send("call/reject", "{}");
                break;
            case ACTION_DEBUG_SEND: {
                String path = intent.getStringExtra("path");
                String json = intent.getStringExtra("json");
                if (path == null) { Log.w(BridgeHub.TAG, "DEBUG_SEND without path"); return; }
                if ("local/call-pulled".equals(path)) { CallMirror.onPulled(c); break; }
                if (!path.startsWith(FrameMux.BRIDGE_PREFIX)) path = FrameMux.BRIDGE_PREFIX + path;
                Log.i(BridgeHub.TAG, "DEBUG_SEND " + path + " (link=" + hub.isLinked() + ")");
                hub.sendDebug(path, json == null ? "{}" : json);
                break;
            }
            case ACTION_DEBUG_RECV: {
                String path = intent.getStringExtra("path");
                String json = intent.getStringExtra("json");
                if (path == null) { Log.w(BridgeHub.TAG, "DEBUG_RECV without path"); return; }
                if (!path.startsWith(FrameMux.BRIDGE_PREFIX)) path = FrameMux.BRIDGE_PREFIX + path;
                hub.inject(path, json);
                break;
            }
            case ACTION_DEBUG_HEALTH:
                Log.i(BridgeHub.TAG, HealthCollectorService.dump(c));
                if (intent.getBooleanExtra("now", false)) HealthCollectorService.debugNow();
                break;
            case ACTION_DEBUG_HEALTH_SIM: {
                Long steps = intent.hasExtra("steps") ? intent.getLongExtra("steps", 0) : null;
                Integer wrist = intent.hasExtra("wrist") ? intent.getIntExtra("wrist", -1) : null;
                Integer hr = intent.hasExtra("hr") ? intent.getIntExtra("hr", 0) : null;
                if (steps == null && wrist == null && hr == null) {
                    Log.w(BridgeHub.TAG, "DEBUG_HEALTH_SIM without steps/wrist/hr");
                    return;
                }
                HealthCollectorService.debugSim(steps, wrist, hr);
                break;
            }
            case ACTION_DEBUG_HEALTH_SYNTH: {
                String profile = intent.getStringExtra("profile");
                if (profile == null || !intent.hasExtra("start") || !intent.hasExtra("minutes")) {
                    Log.w(BridgeHub.TAG, "DEBUG_HEALTH_SYNTH needs --el start, --ei minutes and --es profile");
                    return;
                }
                long start = intent.getLongExtra("start", -1);
                int minutes = intent.getIntExtra("minutes", 0);
                try {
                    List<EpochAggregator.Epoch> epochs = SyntheticEpochs.generate(profile, start, minutes);
                    HealthOutbox outbox = hub.healthOutbox();
                    List<HealthOutbox.Batch> made = outbox.append(epochs);
                    outbox.prune(System.currentTimeMillis());
                    Log.i(BridgeHub.TAG, "DEBUG_HEALTH_SYNTH profile=" + profile + " startMinute=" + start
                            + " minutes=" + minutes + " batches=" + made.size() + " epochs=" + epochs.size());
                    hub.sendPendingHealth();
                } catch (IllegalArgumentException e) {
                    Log.w(BridgeHub.TAG, "DEBUG_HEALTH_SYNTH: " + e.getMessage());
                } catch (Exception e) {
                    Log.w(BridgeHub.TAG, "DEBUG_HEALTH_SYNTH: " + e.getClass().getSimpleName());
                }
                break;
            }
            default:
                Log.i(BridgeHub.TAG, "unknown action: " + action);
        }
    }

    /** After a reply through RemoteInput the notification is re-published with the history
     *  so the watch does not keep showing the sending indicator. */
    private static void markReplied(Context c, String id, CharSequence text) {
        try {
            for (StatusBarNotification sbn : BridgeNotifier.nm(c).getActiveNotifications()) {
                if (!(BridgeNotifier.TAG_PREFIX + id).equals(sbn.getTag())
                        || sbn.getId() != BridgeNotifier.NOTIF_ID) continue;
                Notification.Builder b = Notification.Builder.recoverBuilder(c, sbn.getNotification());
                b.setRemoteInputHistory(new CharSequence[]{text});
                b.setOnlyAlertOnce(true);
                BridgeNotifier.nm(c).notify(sbn.getTag(), sbn.getId(), b.build());
                return;
            }
        } catch (Throwable t) {
            Log.w(BridgeHub.TAG, "reply history id=" + id + ": " + t);
        }
    }
}
