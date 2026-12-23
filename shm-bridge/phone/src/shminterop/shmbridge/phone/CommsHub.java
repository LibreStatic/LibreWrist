package shminterop.shmbridge.phone;

import android.app.ActivityOptions;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.AlarmClock;
import android.service.notification.StatusBarNotification;
import android.telecom.TelecomManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import shminterop.shmbridge.common.AlarmNextPublisher;
import shminterop.shmbridge.common.AlarmWindow;
import shminterop.shmbridge.common.Hello;
import shminterop.shmbridge.common.LinkPolicy;
import shminterop.shmbridge.common.LinkStatus;

/**
 * Phone side of the {@code /__bridge__/} channel (docs/architecture.md).
 *
 * <p>A single thread ({@code bridge-comms-hub}) processes everything: watch frames, events from the
 * notification listener, from the alarm and from calls. This keeps the order stable and nothing
 * network-related runs on the main thread. Logs: tag {@code SHMBridgeComms}, only id, package,
 * path and lengths (never titles, texts, names or numbers).</p>
 *
 * <p>Authorization ({@link LinkPolicy} + {@link PhoneGate}): nothing but hello goes out or is
 * taken in before the watch's hello; the effective capabilities are own ∩ watch, in both
 * directions; notification operations need an id this phone mirrored, alarm operations a ringing
 * alarm, call operations a ringing call.</p>
 *
 * <p>Configuration (prefs {@code comms}, changed with {@code CommsDebugReceiver}, path
 * {@code config}):</p>
 * <ul>
 *   <li>{@code caps}: capabilities that are mirrored, comma-separated. Default {@code alarm}:
 *   with the watch paired through Galaxy Wearable, notifications and calls already arrive
 *   natively, and mirroring them again would duplicate them. {@code notif,alarm,call} = everything.</li>
 * </ul>
 */
final class CommsHub implements BridgeLink.Listener {

    static final String TAG = BridgeLink.TAG;
    static final String P = BridgeLink.PREFIX;
    static final long HELLO_MIN_MS = 3000;
    static final String PREFS = "comms";
    static final String DEFAULT_CAPS = "alarm";

    private static volatile CommsHub instance;
    /** Live link facts for {@link StatusProvider} (exists without a hub). */
    static final LinkStatus LINK = new LinkStatus(LinkPolicy.ROLE_WATCH);

    static CommsHub get(Context ctx) {
        CommsHub h = instance;
        if (h == null) {
            synchronized (CommsHub.class) {
                h = instance;
                if (h == null) instance = h = new CommsHub(ctx.getApplicationContext());
            }
        }
        return h;
    }

    /** The hub if it already exists, else null. Never creates it and never starts the link
     *  (used by {@link StatusProvider}, which must not have side effects). */
    static CommsHub peek() { return instance; }

    final Context ctx;
    final Handler handler;
    final BridgeLink link;
    private long lastHelloSent, lastStateSent, linkUpAt;
    /** Cap on notif/post per sync (the most recent ones); notif/sync lists all. */
    static final int SYNC_MAX_POSTS = 40;
    /** id → key of the mirrored notifications (for dismiss/action/reply/open). */
    private final Map<String, String> keys = new ConcurrentHashMap<>();
    /** An alarm action waits this long, this often, for the events of a newer notification ({@link RingBook#check}). */
    private static final int RING_WAITS = 5;
    private static final long RING_WAIT_MS = 100;

    /** The Clock alarms ringing now, by notification id. Every change is saved ({@link #saveRings}). */
    private final RingBook ringing = new RingBook();
    private static final String K_RINGS = "rings";
    // Accessed only on the hub handler. The retry re-reads both sources, never a captured time.
    // A callback or hello request stays pending across the settling retry, which then reads and
    // sends like that request. The 10-second follow-up alone never adds to the alarm history (a
    // trigger learned there could mark a late genuine ring as a reminder) and sends only a time
    // the link queue has not accepted.
    // A refused send stays pending, so the next read, a timer read included, sends it, even for a
    // time accepted earlier. Once accepted, only a callback or a new hello sends that time again.
    private final AlarmNextPublisher alarmNext = new AlarmNextPublisher();
    // Both run the read directly on the hub handler, so removeCallbacks cancels them completely.
    private final Runnable verifySchedule = () -> readAlarmNext(true);
    private final Runnable retrySchedule = () -> readAlarmNext(true);
    /** Clock notifications found to be pre-alarm reminders: id -> post time of that occurrence. */
    private final Map<String, Long> earlyPosts = new ConcurrentHashMap<>();
    private volatile String callState = "idle";
    private String clockPkg;
    /** Prefs: trigger history per Clock package ({@code clockAlarmHist:<pkg>}) and the packages. */
    private static final String K_CLOCK_HIST = "clockAlarmHist:";
    private static final String K_CLOCK_OWNERS = "clockAlarmOwners";
    /** Settings.Global key where Xiaomi's Clock keeps the real next alarm time (epoch ms, 0 = none). */
    static final String NEXT_ALARM_LONG = "next_alarm_clock_long";
    /**
     * Trigger times of each Clock app's alarms (guards against pre-alarm reminders), by owner
     * package: one app's next-alarm snapshot says nothing about another app's alarms, and only
     * the owner's own triggers can make its notification a reminder. Hub thread only.
     */
    private final Map<String, AlarmWindow> clockAlarms = new java.util.HashMap<>();
    /** Session authorization: own caps, the watch's hello, effective caps. */
    final LinkPolicy policy = new LinkPolicy(LinkPolicy.ROLE_PHONE);

    private CommsHub(Context app) {
        this.ctx = app;
        HandlerThread ht = new HandlerThread("bridge-comms-hub");
        ht.start();
        this.handler = new Handler(ht.getLooper());
        SharedPreferences sp = prefs(app);
        NotifCodec.initSalt(app);
        ringing.restore(sp.getString(K_RINGS, null));
        this.link = new BridgeLink(this, BridgeLink.rfcomm(app));
        policy.setOwnCaps(parseCaps(sp.getString("caps", DEFAULT_CAPS)));
        Log.i(TAG, "config: " + link.describe() + ", caps " + policy.ownCaps());
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static Set<String> parseCaps(String csv) {
        return LinkPolicy.parseCsv(csv);
    }

    /** CommsDebugReceiver path=config: stores caps; takes effect immediately. The watch gets a new
     *  hello (so both sides agree on the effective caps) and a fresh notif/sync. */
    void configure(String capsCsv) {
        SharedPreferences.Editor e = prefs(ctx).edit();
        if (capsCsv != null) {
            e.putString("caps", capsCsv);
            policy.setOwnCaps(parseCaps(capsCsv));
        }
        e.apply();
        Log.i(TAG, "config: saved (caps " + policy.ownCaps() + ")");
        if (capsCsv != null) {
            handler.post(() -> {
                if (!link.isUp()) return;
                sendHello();
                if (policy.isReady()) sendNotifSync();
            });
        }
    }

    /** Own capabilities as csv, in the canonical order. */
    String capsCsv() {
        return LinkPolicy.csv(policy.ownCaps());
    }

    boolean hasPeerHello() { return policy.isReady(); }

    String peerCapsCsv() { return LinkPolicy.csv(policy.peerCaps()); }

    long lastRxAgeMs() { return link.lastRxAgeMs(); }

    boolean isLinkUp() { return link.isUp(); }

    void start() {
        link.start();
    }

    /** The pinned watch changed (associate / revoke): the live session closes and the link starts
     *  over in the new mode. */
    void onAssociationChanged() {
        Log.i(TAG, "association changed: restarting the link");
        link.restart();
    }

    // ---------------------------------------------------------------- link

    /** When the link comes up: own hello. The state goes out only with the watch's hello (no
     *  state is ever sent to a peer that did not introduce itself). */
    @Override public void onLinkUp() {
        policy.reset();
        LINK.sessionUp(link.sessionProto(), link.sessionTransport());
        handler.post(() -> {
            linkUpAt = System.currentTimeMillis();
            sendHello();
        });
    }

    @Override public void onLinkDown() {
        policy.reset();
        LINK.sessionDown();
    }

    /**
     * Reader thread. A hello is validated right here, before the next frame is read, so the
     * session's frame limit is raised in order; every other frame waits for the hub thread.
     */
    @Override public void onFrame(final String path, final byte[] data) {
        if ((P + LinkPolicy.HELLO).equals(path)) {
            Hello h = parseHello(data);
            String why = PhoneGate.acceptHello(policy, LINK, h, link.sessionProto());
            if (why != null) {
                Log.w(TAG, "rx hello refused: " + why);
                // On a secure link a wrong hello (e.g. v1 inside TLS) ends the session: no downgrade.
                if (link.sessionProto() >= 2) link.dropSession();
                return;
            }
            link.raiseFrameLimit();
        }
        handler.post(() -> dispatch(path, data, true));
    }

    /** A hello frame as {@link Hello}; null when it is not valid JSON. */
    static Hello parseHello(byte[] data) {
        try {
            JSONObject o = new JSONObject(new String(data, StandardCharsets.UTF_8));
            List<String> caps = new ArrayList<>();
            JSONArray ca = o.optJSONArray("caps");
            if (ca != null) for (int i = 0; i < ca.length(); i++) caps.add(ca.optString(i, ""));
            return Hello.of(o.optInt("v", 0), o.optString("role", ""), o.optInt("app", -1),
                    o.optInt("proto", 0), caps);
        } catch (Exception e) {
            return null;
        }
    }

    boolean send(String path, JSONObject o) {
        LinkPolicy.Verdict v = policy.outgoing(LinkPolicy.sub(path));
        if (v != LinkPolicy.Verdict.ALLOW) {
            Log.d(TAG, "tx " + path + " not sent (" + v + ")");
            return false;
        }
        byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
        if (b.length > BridgeLink.MAX_JSON) {
            Log.w(TAG, "tx " + path + " dropped: " + b.length + " B > 64 KB");
            return false;
        }
        boolean ok = link.send(path, b);
        Log.d(TAG, "tx " + path + " (" + b.length + " B)" + (ok ? "" : " no link"));
        return ok;
    }

    private void sendHello() {
        try {
            JSONObject o = new JSONObject();
            int v = link.sessionProto();
            o.put("v", v);
            o.put("role", "phone");
            o.put("app", versionCode());
            // A legacy hello tells the watch this build can do better (v1 peers ignore the key).
            if (v < LinkStatus.PROTO) o.put("proto", LinkStatus.PROTO);
            JSONArray ca = new JSONArray();
            for (String c : policy.ownCaps()) ca.put(c);
            o.put("caps", ca);
            if (send(P + "hello", o)) lastHelloSent = System.currentTimeMillis();
        } catch (Exception e) {
            Log.w(TAG, "hello: " + e);
        }
    }

    private int versionCode = -2;

    private int versionCode() {
        if (versionCode == -2) {
            try {
                versionCode = (int) ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).getLongVersionCode();
            } catch (Exception e) {
                versionCode = -1;
            }
        }
        return versionCode;
    }

    /** State messages (idempotent): sent on connect and on every hello received. */
    private void sendState() {
        lastStateSent = System.currentTimeMillis();
        sendNotifSync();
        sendAlarmNext();
        sendCallState(callState);
    }

    // ---------------------------------------------------------------- watch → phone

    private void dispatch(String path, byte[] data, boolean fromLink) {
        String sub = LinkPolicy.sub(path);
        if (fromLink) {
            LinkPolicy.Verdict v = policy.incoming(sub);
            if (v != LinkPolicy.Verdict.ALLOW) {
                Log.i(TAG, "rx " + path + " (" + data.length + " B) dropped: " + v);
                return;
            }
        }
        JSONObject o;
        try {
            o = data.length == 0 ? new JSONObject() : new JSONObject(new String(data, StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "rx " + path + " (" + data.length + " B): invalid JSON");
            return;
        }
        Log.i(TAG, "rx " + path + " (" + data.length + " B)" + (o.has("id") ? " id=" + o.optString("id") : ""));
        if (!LinkPolicy.HELLO.equals(sub)) {
            String id = o.optString("id", "");
            String why = PhoneGate.check(sub, id, keys.containsKey(id), ringing.rings(id),
                    sub != null && sub.startsWith("call/") && isCallRinging());
            if (why != null) {
                Log.i(TAG, "rx " + path + (id.isEmpty() ? "" : " id=" + id) + " refused: " + why);
                return;
            }
        }
        switch (path) {
            case P + "hello":
                if (!fromLink) {  // injected: record it as if it came from the watch
                    String why = policy.acceptHello(parseHello(data), link.sessionProto());
                    if (why != null) { Log.w(TAG, "debug hello refused: " + why); return; }
                }
                // contract rule: reply with own hello only if we did not send one within 3 s
                if (System.currentTimeMillis() - lastHelloSent > HELLO_MIN_MS) sendHello();
                sendState();
                break;
            case P + "notif/dismiss": notifDismiss(o.optString("id")); break;
            case P + "notif/action": notifAction(o.optString("id"), o.optInt("i", -1), null); break;
            case P + "notif/reply": notifAction(o.optString("id"), o.optInt("i", -1), o.optString("text", "")); break;
            case P + "notif/open": notifOpen(o.optString("id")); break;
            case P + "alarm/snooze": alarmControl(o.optString("id"), o.optLong("ring", 0), true, 0, 0); break;
            case P + "alarm/dismiss": alarmControl(o.optString("id"), o.optLong("ring", 0), false, 0, 0); break;
            case P + "call/answer": callControl(true); break;
            case P + "call/reject": callControl(false); break;
            case P + "call/pulled": CallNotice.show(ctx); break;
            default: Log.i(TAG, "rx " + path + ": no handler");
        }
    }

    /** A call is ringing right now ({@code TelephonyManager.getCallState()}, which works on every
     *  supported API level, unlike the API 31+ callback; it needs READ_PHONE_STATE from API 31).
     *  Any error reads as "not ringing", so call operations fail closed. */
    @SuppressWarnings("deprecation")
    private boolean isCallRinging() {
        try {
            android.telephony.TelephonyManager tm = ctx.getSystemService(android.telephony.TelephonyManager.class);
            return tm != null && tm.getCallState() == android.telephony.TelephonyManager.CALL_STATE_RINGING;
        } catch (Exception e) {
            Log.w(TAG, "call: ringing state unreadable (" + e.getClass().getSimpleName() + ")");
            return false;
        }
    }

    /** The active notification behind a mirrored id; only ids this phone sent are resolved. */
    private StatusBarNotification findById(String id) {
        BridgeNotificationListener l = BridgeNotificationListener.instance;
        if (l == null || id == null || id.isEmpty()) return null;
        StatusBarNotification[] act;
        try {
            act = l.getActiveNotifications();
        } catch (Exception e) {
            return null;
        }
        if (act == null) return null;
        String key = keys.get(id);
        if (key == null) return null;
        for (StatusBarNotification s : act) if (key.equals(s.getKey())) return s;
        return null;
    }

    private void notifDismiss(String id) {
        BridgeNotificationListener l = BridgeNotificationListener.instance;
        StatusBarNotification s = findById(id);
        if (l == null || s == null) {
            Log.i(TAG, "notif/dismiss id=" + id + ": not active (or no listener)");
            return;
        }
        try {
            l.cancelNotification(s.getKey());
            Log.i(TAG, "notif/dismiss id=" + id + " pkg=" + s.getPackageName() + ": cancelled");
        } catch (Exception e) {
            Log.w(TAG, "notif/dismiss id=" + id + ": " + e.getClass().getSimpleName());
        }
    }

    /** Options so the PendingIntent uses the own BAL exemption (appop
     *  SYSTEM_ALERT_WINDOW): since Android 14 the sender has to opt in explicitly. */
    static Bundle balOptions() {
        if (Build.VERSION.SDK_INT < 34) return null;
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setPendingIntentBackgroundActivityStartMode(Build.VERSION.SDK_INT >= 36
                ? ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                : ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
        return o.toBundle();
    }

    private boolean sendPi(PendingIntent pi, Intent fill) {
        try {
            pi.send(ctx, 0, fill, null, null, null, balOptions());
            return true;
        } catch (Exception e) {
            Log.w(TAG, "PendingIntent: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private void notifAction(String id, int i, String replyText) {
        StatusBarNotification s = findById(id);
        String what = replyText == null ? "notif/action" : "notif/reply";
        if (s == null) {
            Log.i(TAG, what + " id=" + id + ": not active");
            return;
        }
        Notification n = s.getNotification();
        if (n.actions == null || i < 0 || i >= n.actions.length || n.actions[i].actionIntent == null) {
            Log.i(TAG, what + " id=" + id + " i=" + i + ": no such action");
            return;
        }
        Notification.Action a = n.actions[i];
        Intent fill = null;
        if (replyText != null) {
            RemoteInput[] ris = a.getRemoteInputs();
            if (ris == null || ris.length == 0) {
                Log.i(TAG, what + " id=" + id + " i=" + i + ": the action does not accept a reply");
                return;
            }
            fill = new Intent();
            Bundle res = new Bundle();
            for (RemoteInput ri : ris) res.putCharSequence(ri.getResultKey(), replyText);
            RemoteInput.addResultsToIntent(ris, fill, res);
            RemoteInput.setResultsSource(fill, RemoteInput.SOURCE_FREE_FORM_INPUT);
        }
        boolean ok = sendPi(a.actionIntent, fill);
        Log.i(TAG, what + " id=" + id + " pkg=" + s.getPackageName() + " i=" + i
                + (replyText != null ? " len=" + replyText.length() : "") + (ok ? ": sent" : ": failed"));
    }

    private void notifOpen(String id) {
        StatusBarNotification s = findById(id);
        if (s == null) {
            Log.i(TAG, "notif/open id=" + id + ": not active");
            return;
        }
        PendingIntent ci = s.getNotification().contentIntent;
        boolean ok = ci != null && sendPi(ci, null);
        if (!ok) {
            try {  // no contentIntent: open the app (also with the BAL exemption)
                Intent li = ctx.getPackageManager().getLaunchIntentForPackage(s.getPackageName());
                if (li != null) {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(li);
                    ok = true;
                }
            } catch (Exception e) {
                Log.w(TAG, "notif/open launcher: " + e.getClass().getSimpleName());
            }
        }
        Log.i(TAG, "notif/open id=" + id + " pkg=" + s.getPackageName() + (ok ? ": sent" : ": failed"));
    }

    // ---------------------------------------------------------------- notifications

    void onNotifPosted(StatusBarNotification sbn, android.service.notification.NotificationListenerService.RankingMap rm) {
        handler.post(() -> {
            try {
                String id = NotifCodec.idOf(sbn.getKey());
                String signals = NotifCodec.alarmSignals(sbn, clockPackage());
                if (signals != null) Log.i(TAG, "alarm/seen id=" + id + " " + signals);
                if (NotifCodec.isRingingAlarm(sbn, clockPackage())) {
                    // Only a new occurrence is checked by time: an id already ringing keeps
                    // ringing until the Clock app drops it, as before.
                    if (!ringing.rings(id) && !ringAllowed(sbn, id)) {
                        // A pre-alarm reminder: neither a ring nor an ordinary notification (its
                        // Snooze/Dismiss actions belong to the alarm capability).
                        if (keys.remove(id) != null) sendRemove(id, "cancel");
                        return;
                    }
                    keys.put(id, sbn.getKey());
                    boolean ring = ringing.posted(id, sbn.getPostTime());
                    saveRings();
                    if (ring) {
                        send(P + "alarm/ring", NotifCodec.alarmRing(sbn, ringing.name(id)));
                        Log.i(TAG, "alarm/ring id=" + id + " pkg=" + sbn.getPackageName());
                    }
                    return;
                }
                if (ringEnded(id)) sendAlarmStop(id);  // same key, no longer ringing (e.g. snoozed)
                if (!policy.allows(LinkPolicy.NOTIF)) return;
                if (!NotifCodec.passes(ctx, sbn, rm)) {
                    if (keys.remove(id) != null) sendRemove(id, "cancel");  // no longer qualifies
                    return;
                }
                keys.put(id, sbn.getKey());
                JSONObject o = NotifCodec.post(ctx, sbn, rm);
                send(P + "notif/post", o);
                Log.i(TAG, "notif/post id=" + id + " pkg=" + sbn.getPackageName()
                        + " cat=" + o.optString("cat") + " actions=" + o.optJSONArray("actions").length());
            } catch (Exception e) {
                Log.w(TAG, "notif/post: " + e.getClass().getSimpleName());
            }
        });
    }

    void onNotifRemoved(StatusBarNotification sbn, int reason) {
        handler.post(() -> {
            String id = NotifCodec.idOf(sbn.getKey());
            earlyPosts.remove(id);
            if (ringEnded(id)) {
                sendAlarmStop(id);
                keys.remove(id);
                return;
            }
            if (keys.remove(id) == null) return;  // never mirrored
            String why;
            switch (reason) {
                case android.service.notification.NotificationListenerService.REASON_CLICK: why = "click"; break;
                case android.service.notification.NotificationListenerService.REASON_APP_CANCEL:
                case android.service.notification.NotificationListenerService.REASON_APP_CANCEL_ALL:
                case android.service.notification.NotificationListenerService.REASON_PACKAGE_CHANGED:
                case android.service.notification.NotificationListenerService.REASON_PACKAGE_SUSPENDED:
                    why = "app"; break;
                default: why = "cancel";
            }
            sendRemove(id, why);
        });
    }

    void onListenerConnected() {
        handler.post(() -> {
            // The link may still be down after a process restart: take the live rings up again before
            // their next events, which can change the post time that tells they are the same.
            BridgeNotificationListener l = BridgeNotificationListener.instance;
            try {
                StatusBarNotification[] act = l == null ? null : l.getActiveNotifications();
                if (act != null) for (StatusBarNotification s : act) {
                    if (NotifCodec.isRingingAlarm(s, clockPackage())) {
                        ringing.seenAgain(NotifCodec.idOf(s.getKey()), s.getPostTime());
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "rings: " + e.getClass().getSimpleName());
            }
            sendNotifSync();
        });
    }

    private void sendRemove(String id, String why) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("why", why);
            send(P + "notif/remove", o);
            Log.i(TAG, "notif/remove id=" + id + " why=" + why);
        } catch (Exception ignored) {}
    }

    /** Re-publishes the active ones that pass the filter and sends the full list (notif/sync). */
    private void sendNotifSync() {
        BridgeNotificationListener l = BridgeNotificationListener.instance;
        if (l == null) {
            Log.i(TAG, "notif/sync: listener not connected (cmd notification allow_listener …)");
            return;
        }
        if (!link.isUp() || !policy.isReady()) return;
        try {
            StatusBarNotification[] act = l.getActiveNotifications();
            android.service.notification.NotificationListenerService.RankingMap rm = l.getCurrentRanking();
            JSONArray ids = new JSONArray();
            keys.clear();
            int n = 0, posted = 0;
            if (act != null) {
                // most recent first: if there are more than SYNC_MAX_POSTS, the old ones only go in ids
                java.util.Arrays.sort(act, (a, b) -> Long.compare(b.getPostTime(), a.getPostTime()));
                for (StatusBarNotification s : act) {
                    String id = NotifCodec.idOf(s.getKey());
                    if (NotifCodec.isRingingAlarm(s, clockPackage())) {
                        if (!ringing.rings(id) && !ringAllowed(s, id)) continue;  // reminder: not mirrored
                        keys.put(id, s.getKey());
                        ringing.seen(id, s.getPostTime());
                        saveRings();
                        send(P + "alarm/ring", NotifCodec.alarmRing(s, ringing.name(id)));
                        continue;
                    }
                    if (!policy.allows(LinkPolicy.NOTIF) || !NotifCodec.passes(ctx, s, rm)) continue;
                    keys.put(id, s.getKey());
                    if (posted < SYNC_MAX_POSTS) {
                        send(P + "notif/post", NotifCodec.post(ctx, s, rm));
                        posted++;
                    }
                    ids.put(id);
                    n++;
                }
            }
            JSONObject o = new JSONObject();
            o.put("ids", ids);
            send(P + "notif/sync", o);
            Log.i(TAG, "notif/sync: " + n + " active, " + posted + " posted");
        } catch (Exception e) {
            Log.w(TAG, "notif/sync: " + e.getClass().getSimpleName());
        }
    }

    // ---------------------------------------------------------------- alarms

    String clockPackage() {
        if (clockPkg == null) {
            try {
                android.content.pm.ResolveInfo ri = ctx.getPackageManager().resolveActivity(
                        new Intent(AlarmClock.ACTION_SET_ALARM), 0);
                clockPkg = ri != null && ri.activityInfo != null ? ri.activityInfo.packageName : "";
            } catch (Exception e) {
                clockPkg = "";
            }
        }
        return clockPkg;
    }

    /**
     * alarm/next: the phone's next alarm, used by the watch as a fallback when no ring arrives.
     * {@code getNextAlarmClock()} returns the next {@code setAlarmClock()} of ANY app (reminders,
     * calendars, sleep trackers...), whose fire never posts a Clock-app ring; mirroring it made the
     * watch ring on its own at unrelated times. Only the Clock app's alarm is mirrored: when another
     * app owns the next alarm clock, or it names no owner, the time comes from Xiaomi's setting
     * ({@link AlarmWindow#behindAnother}); without it t=null (the Clock alarm still rings on the
     * watch through its notification while the link is up).
     *
     * <p>Every Clock trigger time seen here (and in {@link #ringAllowed}) goes into a short
     * {@link AlarmWindow} history: a Clock-app alarm notification only counts as the ring when
     * it is posted near a known trigger time. The "upcoming alarm" reminders some Clock apps post
     * 1 h and 15 min ahead look like the ring otherwise.</p>
     */
    void sendAlarmNext() {
        handler.post(() -> readAlarmNext(false));
    }

    /** Runs on the hub handler. {@code timer}: the settling retry or the 10-second follow-up. */
    private void readAlarmNext(boolean timer) {
        {
            // Kept pending even if the read below fails, for the next timer read.
            if (!timer) alarmNext.requested();
            try {
                NextAlarm next = nextAlarm();
                long t = next.t;
                AlarmNextPublisher.Step step = alarmNext.read(timer, next.clock == null ? 0 : next.android, t,
                        android.os.SystemClock.elapsedRealtime());
                handler.removeCallbacks(retrySchedule);
                if (next.clock != null) recordClockAlarm(next.clock, next.reported, t, step.learn);
                else if (next.none) forgetFutureClockAlarms();
                if (step.cancelFollowUp) handler.removeCallbacks(verifySchedule);
                if (step.retryIn >= 0) {
                    handler.postDelayed(retrySchedule, step.retryIn);
                    return;
                }
                if (step.followUpIn >= 0) handler.postDelayed(verifySchedule, step.followUpIn);
                if (!step.send) {
                    Log.i(TAG, "alarm/next t=" + (t == 0 ? "null" : String.valueOf(t))
                            + " unchanged on re-read, not resent");
                    return;
                }
                JSONObject o = new JSONObject();
                o.put("t", t > 0 ? (Object) t : JSONObject.NULL);
                if (send(P + "alarm/next", o)) alarmNext.accepted(t);
                Log.i(TAG, "alarm/next t=" + (t == 0 ? "null" : String.valueOf(t)) + next.note());
            } catch (Exception e) {
                Log.w(TAG, "alarm/next: " + e.getClass().getSimpleName());
            }
        }
    }

    /** The Clock app's next alarm, as far as Android and Xiaomi's setting tell. */
    private static final class NextAlarm {
        /** No app has an alarm clock. */
        boolean none;
        /** Android's time and its owner, a Clock app or not. */
        long android;
        String owner;
        /** The Clock app that {@link #reported} and {@link #t} belong to; null if unknown. */
        String clock;
        /** The Clock app's trigger for the ring history (it may be a pre-alert), and the real ring; 0: none. */
        long reported, t;

        /** For the log: where the time comes from. */
        String note() {
            if (none) return " owner=null";
            if (clock == null) return " owner=" + owner + " (not the Clock app, not mirrored)";
            if (!clock.equals(owner)) return " owner=" + owner + " (not the Clock app, " + NEXT_ALARM_LONG + " used)";
            return (t != android ? " (alarm clock " + android + " is a pre-alert)" : "") + " owner=" + owner;
        }
    }

    private NextAlarm nextAlarm() {
        NextAlarm n = new NextAlarm();
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        AlarmManager.AlarmClockInfo ai = am == null ? null : am.getNextAlarmClock();
        if (ai == null) {
            n.none = true;
            return n;
        }
        n.android = ai.getTriggerTime();
        n.owner = ai.getShowIntent() == null ? null : ai.getShowIntent().getCreatorPackage();
        if (n.owner != null && ClockRing.isClockPackage(n.owner, clockPackage())) {
            n.clock = n.owner;
            n.reported = n.android;
            n.t = ClockRing.XIAOMI_CLOCK.equals(n.owner)
                    ? AlarmWindow.realTrigger(n.android, xiaomiNextAlarm()) : n.android;
            return n;
        }
        long t = AlarmWindow.behindAnother(n.android, xiaomiNextAlarm(), System.currentTimeMillis());
        if (t >= 0) {
            n.clock = ClockRing.XIAOMI_CLOCK;
            n.reported = n.t = t;
        }
        return n;
    }

    /** Only Xiaomi Clock supplies this setting (0: no ring). AOSP shares its package but lacks the key: -1. */
    private long xiaomiNextAlarm() {
        try {
            return android.provider.Settings.Global.getLong(ctx.getContentResolver(), NEXT_ALARM_LONG, -1L);
        } catch (SecurityException e) {
            Log.w(TAG, "alarm/next: " + NEXT_ALARM_LONG + " not readable");
            return -1L;
        }
    }

    private AlarmWindow clockAlarms(String pkg) {
        AlarmWindow w = clockAlarms.get(pkg);
        if (w == null) {
            w = AlarmWindow.parse(prefs(ctx).getString(K_CLOCK_HIST + pkg, null));
            clockAlarms.put(pkg, w);
        }
        return w;
    }

    private void saveClockAlarms(String pkg, AlarmWindow w) {
        Set<String> owners = new java.util.HashSet<>(
                prefs(ctx).getStringSet(K_CLOCK_OWNERS, java.util.Collections.emptySet()));
        owners.add(pkg);
        prefs(ctx).edit().putString(K_CLOCK_HIST + pkg, w.serialize())
                .putStringSet(K_CLOCK_OWNERS, owners).apply();
    }

    /** No next alarm clock at all: every Clock app's alarms still ahead were cancelled. */
    private void forgetFutureClockAlarms() {
        long now = System.currentTimeMillis();
        for (String pkg : prefs(ctx).getStringSet(K_CLOCK_OWNERS, java.util.Collections.emptySet())) {
            AlarmWindow w = clockAlarms(pkg);
            w.forgetFuture(now);
            saveClockAlarms(pkg, w);
        }
    }

    /** {@code learn} false (the follow-up read alone): only forget cancelled triggers. */
    private void recordClockAlarm(String owner, long reported, long resolved, boolean learn) {
        long t = AlarmWindow.notificationTrigger(reported, resolved);
        if (t != 0 && !learn) return;
        AlarmWindow w = clockAlarms(owner);
        if (t == 0) w.forgetFuture(System.currentTimeMillis());
        else w.record(t, System.currentTimeMillis());
        saveClockAlarms(owner, w);
    }

    /**
     * Whether a notification that looks like a ringing Clock alarm is the ring, by time. Records
     * the Clock app's live next alarm if it is known, then checks {@link AlarmWindow}. Only an
     * affirmative "a known Clock alarm is still ahead and none is near" (pre-alarm reminder)
     * refuses; no knowledge keeps the old behaviour (ring). A notification occurrence (id and
     * post time) once found to be a reminder stays one, even if the alarm is cancelled meanwhile.
     */
    private boolean ringAllowed(StatusBarNotification sbn, String id) {
        Long early = earlyPosts.get(id);
        if (early != null && early == sbn.getPostTime()) return false;
        try {
            NextAlarm next = nextAlarm();
            if (next.clock != null) recordClockAlarm(next.clock, next.reported, next.t, true);
            else if (next.none) forgetFutureClockAlarms();
            long now = System.currentTimeMillis();
            long posted = sbn.getPostTime() > 0 ? Math.min(sbn.getPostTime(), now) : now;
            AlarmWindow w = clockAlarms(sbn.getPackageName());
            if (w.decide(posted, now) == AlarmWindow.Verdict.EARLY) {
                long t = w.nearestFuture(posted);
                Log.i(TAG, "alarm/early id=" + id + " next=" + t + " (" + ((t - posted) / 1000)
                        + " s after the post): pre-alarm reminder, not mirrored");
                earlyPosts.put(id, sbn.getPostTime());
                return false;
            }
            earlyPosts.remove(id);
        } catch (Exception e) {
            Log.w(TAG, "alarm/window: " + e.getClass().getSimpleName());
        }
        return true;
    }

    /** {@code id} no longer rings; true when it did. */
    private boolean ringEnded(String id) {
        if (!ringing.removed(id)) return false;
        saveRings();
        return true;
    }

    /** So that a ring keeps its name if this process dies: the watch's action names it. */
    private void saveRings() {
        prefs(ctx).edit().putString(K_RINGS, ringing.save()).apply();
    }

    private void sendAlarmStop(String id) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            send(P + "alarm/stop", o);
            Log.i(TAG, "alarm/stop id=" + id);
        } catch (Exception ignored) {}
    }

    /**
     * alarm/snooze|dismiss: in order (1) the action of the Clock app's notification,
     * (2) ACTION_SNOOZE_ALARM / ACTION_DISMISS_ALARM (ALARM_SEARCH_MODE_NEXT) to that
     * app with the BAL exemption, (3) cancelNotification. After each step it checks at 2.5 s whether the
     * alarm is still ringing; if so, it moves on to the next one. {@code named} is the ring the user
     * acted on (0 from an older watch bridge: the one ringing now); every step checks it again, so
     * neither a late action nor a retry reaches a later ring under the same id. {@code waits}: how
     * often this step waited for the events of a notification newer than the last one handled. If
     * none explains it, the action is not applied and the watch rings again, under a new name.
     */
    private void alarmControl(final String id, final long named, final boolean snooze, final int step, final int waits) {
        final String what = snooze ? "alarm/snooze" : "alarm/dismiss";
        StatusBarNotification s = findById(id);
        if (s == null || !NotifCodec.isRingingAlarm(s, clockPackage())) {
            if (step == 0) Log.i(TAG, what + " id=" + id + ": the alarm is not ringing");
            else Log.i(TAG, what + " id=" + id + ": resolved at step " + step);
            return;
        }
        RingBook.Check check = ringing.check(id, named, s.getPostTime());
        if (check == RingBook.Check.OVER) {
            Log.i(TAG, what + " id=" + id + (step == 0 ? ": that ring is over" : ": resolved at step " + step));
            return;
        }
        final long ring = ringing.name(id);
        if (check == RingBook.Check.WAIT) {
            if (waits < RING_WAITS) {
                handler.postDelayed(() -> alarmControl(id, ring, snooze, step, waits + 1), RING_WAIT_MS);
                return;
            }
            Log.w(TAG, what + " id=" + id + ": the notification changed without an event, the watch rings again");
            ringing.renamed(id, s.getPostTime());
            saveRings();
            try {
                send(P + "alarm/ring", NotifCodec.alarmRing(s, ringing.name(id)));
            } catch (org.json.JSONException e) {
                Log.w(TAG, "alarm/ring: " + e.getClass().getSimpleName());
            }
            return;
        }
        boolean tried = false;
        switch (step) {
            case 0: {
                int i = NotifCodec.actionIndex(s.getNotification(), snooze ? ClockRing.SNOOZE : ClockRing.DISMISS);
                if (i >= 0) tried = sendPi(s.getNotification().actions[i].actionIntent, null);
                Log.i(TAG, what + " id=" + id + " step 1 (notification action): "
                        + (i < 0 ? "no action" : tried ? "sent" : "failed"));
                break;
            }
            case 1: {
                try {
                    Intent it = new Intent(snooze ? AlarmClock.ACTION_SNOOZE_ALARM : AlarmClock.ACTION_DISMISS_ALARM);
                    if (!snooze) it.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_NEXT);
                    // The app that rings, not the default Clock app: another one may have its own alarm.
                    it.setPackage(s.getPackageName());
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(it);
                    tried = true;
                } catch (Exception e) {
                    Log.w(TAG, what + " step 2: " + e.getClass().getSimpleName());
                }
                Log.i(TAG, what + " id=" + id + " step 2 (AlarmClock intent): " + (tried ? "sent" : "failed"));
                break;
            }
            case 2: {
                BridgeNotificationListener l = BridgeNotificationListener.instance;
                if (l != null) {
                    try {
                        l.cancelNotification(s.getKey());
                        tried = true;
                    } catch (Exception ignored) {}
                }
                Log.i(TAG, what + " id=" + id + " step 3 (cancelNotification): " + (tried ? "done" : "failed"));
                return;
            }
            default:
                return;
        }
        handler.postDelayed(() -> alarmControl(id, ring, snooze, step + 1, 0), tried ? 2500 : 0);
    }

    // ---------------------------------------------------------------- calls

    void onCallState(String s) {
        handler.post(() -> {
            if (s.equals(callState)) return;
            callState = s;
            sendCallState(s);
        });
    }

    private void sendCallState(String s) {
        try {
            JSONObject o = new JSONObject();
            o.put("s", s);
            send(P + "call/state", o);
            Log.i(TAG, "call/state " + s);
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void callControl(boolean answer) {
        TelecomManager tm = (TelecomManager) ctx.getSystemService(Context.TELECOM_SERVICE);
        boolean ok = false;
        try {
            if (answer) {
                tm.acceptRingingCall();
                ok = true;
            } else {
                ok = tm.endCall();
            }
        } catch (SecurityException e) {
            Log.w(TAG, "call: missing ANSWER_PHONE_CALLS (pm grant --user 0 …)");
        } catch (Exception e) {
            Log.w(TAG, "call: " + e.getClass().getSimpleName());
        }
        if (!answer && !ok) {
            // fallback: the "reject" action of the mirrored call notification
            for (Map.Entry<String, String> en : keys.entrySet()) {
                StatusBarNotification s = findById(en.getKey());
                if (s == null || !Notification.CATEGORY_CALL.equals(s.getNotification().category)) continue;
                int i = NotifCodec.actionIndex(s.getNotification(), NotifCodec.DECLINE);
                if (i >= 0) ok = sendPi(s.getNotification().actions[i].actionIntent, null);
                break;
            }
        }
        Log.i(TAG, (answer ? "call/answer" : "call/reject") + (ok ? ": done" : ": failed"));
    }

    // ---------------------------------------------------------------- debugging

    /** CommsDebugReceiver: sends a frame to the watch, or (inject) processes it as if
     *  it had arrived from the watch. */
    void debug(final String path, final String json, final boolean inject) {
        handler.post(() -> {
            byte[] b = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
            if (inject) {
                Log.i(TAG, "debug: injecting " + path + " (" + b.length + " B) as if it came from the watch");
                dispatch(path, b, false);
            } else {
                boolean ok = link.send(path, b);
                Log.i(TAG, "debug: tx " + path + " (" + b.length + " B)" + (ok ? "" : " no link"));
            }
        });
    }

    String status() {
        return "link " + (link.isUp() ? "up" : "down") + " (" + link.describe() + ")"
                + "; hello " + (policy.isReady() ? "yes" : "no") + " peer caps [" + peerCapsCsv() + "]"
                + "; caps " + capsCsv() + " effective [" + LinkPolicy.csv(policy.effectiveCaps()) + "]"
                + "; listener " + (BridgeNotificationListener.instance != null ? "connected" : "not connected")
                + "; mirrored " + keys.size() + "; call " + callState;
    }
}
