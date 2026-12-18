package shminterop.shmbridge.phone;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;

/**
 * The watch data sync (the "2-way common sync") of Health+ toward the emulated watch
 * (docs/shealth-watch-link.md, "Data sync"). Registered for {@link #RECEIVER}.
 *
 * <ul>
 *   <li>Phone REQUEST with action {@code REQUEST_DATA} or {@code SYNC_DATA}: answered with a
 *       RESPONSE (same sequence number) whose body is a {@code SYNC_RESPONSE} with
 *       {@code result:"SUCCESS"} and the same action. Without the ack Health+ logs
 *       {@code [ERROR | SYNC_DATA] ... Error : 1}.</li>
 *   <li>The phone's {@code SYNC_DATA} may carry its periodization schedule rows (we ask for them
 *       in the capability): the init-test {@code programId} and {@code scheduleId} are cached per
 *       {@code coach_id} and kept in the preferences.</li>
 *   <li>After acking a {@code SYNC_DATA} the watch answers with its own {@code SYNC_DATA} REQUEST
 *       (sequence numbers from {@link #FIRST_SEQ} up, never colliding with the phone's counter):
 *       the pending Running coach result rows whose ids are known, or an empty "nothing to
 *       deliver" close, always {@code is_last_chunk=true}. A two-way sync is a {@code REQUEST_DATA}
 *       followed by a {@code SYNC_DATA}; a bare {@code SYNC_DATA} is a one-way sync
 *       ({@code SYNC_DATA_FOR_ONE_WAY}, e.g. the weight-management sync Health+ asks for after
 *       every calorie refresh). A one-way sync gets rows only, never the empty close: Health+
 *       answers our close with a plain {@code DATA_UPDATED} broadcast, which refreshes calories
 *       and requests the next one-way sync, an endless loop.</li>
 *   <li>The phone's RESPONSE to that REQUEST arrives at the same receiver; delivered rows are
 *       dropped from the queue on {@code SUCCESS} only.</li>
 * </ul>
 *
 * <p>Logs and the status carry counts, sequence numbers and result tokens only, never health
 * values or ids. Pure Java; thread-safe.</p>
 */
final class WatchSyncHandler implements WatchMessageHandler, RunningCoachHandler.SkipListener {

    /** The watch app's sync manager as Health+ addresses it (not rewritten by the package rename). */
    static final String RECEIVER = "com.samsung.tizengear.app.shealth.wearable.syncmanager";
    /** Health+'s sync manager, the receiver of our watch-initiated REQUESTs. */
    static final String PHONE_SYNC = "com.samsung.android.app.shealth.wearable.syncmanager";
    /** The {@code device} key of our requests: our device type as a decimal string. */
    static final String DEVICE = "10032";

    static final String T_SCHEDULE = "com.samsung.shealth.exercise.periodization_training_schedule";
    static final String T_RESULT = "com.samsung.shealth.exercise.periodization_training_result";

    /**
     * {@code pkg_name} of the result row. INFERRED: the data manifests name this owner package;
     * the renamed Health+ may expect its own package instead. One constant, change it here.
     */
    static final String PKG_NAME = "com.sec.android.app.shealth";
    /** {@code create_sh_ver} and {@code modify_sh_ver}: any positive long (null rows get cleaned up). */
    static final long CREATE_SH_VER = 1L;
    /** Status ordinal of SKIP in the app's enum (NONE 0, PASS 1, SKIP 2, ...). */
    static final long STATUS_SKIP = 2L;
    /** Level used for {@code level_test_result} when the skip request carried none. INFERRED. */
    static final long DEFAULT_LEVEL = 1L;

    /** First sequence number of our own counter (the phone's counter is small). */
    static final long FIRST_SEQ = 1_000_000L;
    private static final long SEQ_WRAP = 2_000_000_000L;
    /** Health+'s stage timer; an unanswered request stops blocking its rows after this long. */
    static final long IN_FLIGHT_MS = 120_000L;
    private static final int MAX_PENDING = 20;

    static final String K_CACHE = "sync_cache";
    static final String K_PENDING = "sync_pending";
    static final String K_SEQ = "sync_seq";

    /** Sends a watch-initiated REQUEST ({@link WatchDispatcher#sendRequest}). */
    interface Requester {
        boolean send(String type, String sender, String receiver, String device, long seq, String body);
    }

    private static final class Ids {
        final String programId, scheduleId;
        final long updateTime;
        Ids(String programId, String scheduleId, long updateTime) {
            this.programId = programId;
            this.scheduleId = scheduleId;
            this.updateTime = updateTime;
        }
    }

    private static final class Pending {
        final String coachId, datauuid, resultUuid;
        final long time, offset, level;
        Pending(String coachId, String datauuid, String resultUuid, long time, long offset, long level) {
            this.coachId = coachId;
            this.datauuid = datauuid;
            this.resultUuid = resultUuid;
            this.time = time;
            this.offset = offset;
            this.level = level;
        }
    }

    private static final class InFlight {
        final List<String> uuids;
        final long at;
        InFlight(List<String> uuids, long at) { this.uuids = uuids; this.at = at; }
    }

    private final WatchState.Store store;
    private final Consumer<String> log;
    private final Requester requester;
    private final Supplier<String> deviceId;
    private final LongSupplier clock;
    private final LongUnaryOperator offsetMs;
    private final Supplier<String> uuids;

    private final Map<String, Ids> cache = new LinkedHashMap<>();
    private final List<Pending> pending = new ArrayList<>();
    private final Map<Long, InFlight> inFlight = new HashMap<>();
    private String lastAction = "none";
    /** A {@code REQUEST_DATA} arrived and its {@code SYNC_DATA} has not yet: a two-way sync. */
    private boolean twoWay;
    private String lastResult = "none";
    private String lastError = "none";

    /**
     * @param offsetMs maps a time (epoch ms) to the device's time zone offset (ms)
     * @param uuids    fresh random UUID text (36 characters)
     */
    WatchSyncHandler(WatchState.Store store, Consumer<String> log, Requester requester,
                     Supplier<String> deviceId, LongSupplier clock, LongUnaryOperator offsetMs,
                     Supplier<String> uuids) {
        this.store = store;
        this.log = log;
        this.requester = requester;
        this.deviceId = deviceId;
        this.clock = clock;
        this.offsetMs = offsetMs;
        this.uuids = uuids;
        load();
    }

    // ---------------------------------------------------------------- inbound

    @Override public boolean handle(WatchEnvelope request, WatchReplier replier) {
        if ("RESPONSE".equals(request.message) || "ERROR".equals(request.message)) {
            onResponse(request);
            return true;
        }
        if (!"REQUEST".equals(request.message)) return false;
        List<Object> arr = bodyArray(request.body, "SYNC_REQUEST");
        Map<String, Object> info = messageInfo(arr);
        String action = token(info == null ? null : info.get("action"));
        if (!"REQUEST_DATA".equals(action) && !"SYNC_DATA".equals(action)) {
            log.accept("sync: seq=" + request.sequence + " action=" + action + ": not handled");
            return false;
        }
        boolean acked = replier.reply(ackBody(action));
        synchronized (this) {
            lastAction = action + " acked";
            if (!acked) lastError = "ack not sent";
        }
        log.accept("sync: phone " + action + " seq=" + request.sequence + ": " + (acked ? "acked" : "ack failed"));
        boolean close;
        synchronized (this) {
            close = twoWay && "SYNC_DATA".equals(action);
            twoWay = "REQUEST_DATA".equals(action);
        }
        if ("SYNC_DATA".equals(action)) {
            try {
                ingest(arr);
            } catch (RuntimeException e) {
                synchronized (this) { lastError = "ingest " + e.getClass().getSimpleName(); }
                log.accept("sync: rows unreadable (" + e.getClass().getSimpleName() + ")");
            }
            sendSync(close);
        }
        return true;
    }

    /** The RESPONSE to one of our REQUESTs. */
    private synchronized void onResponse(WatchEnvelope env) {
        List<Object> arr = bodyArray(env.body, "SYNC_RESPONSE");
        Map<String, Object> info = messageInfo(arr);
        String action = info == null ? "unknown" : token(info.get("action"));
        String result = info == null ? ("ERROR".equals(env.message) ? "ERROR" : "UNPARSEABLE") : token(info.get("result"));
        int unknown = unknownCount(arr, info);
        InFlight f = inFlight.remove(env.sequence);
        if (f == null) {
            log.accept("sync: response seq=" + env.sequence + " action=" + action + " result=" + result
                    + ": not ours, ignored");
            return;
        }
        lastAction = action + " sent";
        lastResult = result;
        boolean ok = "SUCCESS".equals(result);
        if (ok) {
            int before = pending.size();
            for (Iterator<Pending> it = pending.iterator(); it.hasNext(); ) {
                if (f.uuids.contains(it.next().datauuid)) it.remove();
            }
            if (pending.size() != before) savePending();
        } else {
            lastError = result;
        }
        log.accept("sync: response seq=" + env.sequence + " action=" + action + " result=" + result
                + " unknown_data=" + unknown + " rows=" + f.uuids.size()
                + (ok ? ": delivered rows cleared" : ": rows kept"));
    }

    // ---------------------------------------------------------------- Running coach

    /** A skipped level test: queue one SKIP result row for the coach. */
    @Override public synchronized void onSkip(String coachId, long level) {
        if (coachId == null || coachId.isEmpty()) {
            log.accept("sync: skip without coach id, no result row queued");
            return;
        }
        for (Pending p : pending) {
            if (p.coachId.equals(coachId)) {
                log.accept("sync: skip result already queued (pending=" + pending.size() + ")");
                return;
            }
        }
        long now = clock.getAsLong();
        pending.add(new Pending(coachId, uuids.get(), uuids.get(), now, offsetMs.applyAsLong(now),
                level > 0 ? level : DEFAULT_LEVEL));
        while (pending.size() > MAX_PENDING) pending.remove(0);
        savePending();
        log.accept("sync: skip result queued (pending=" + pending.size() + ", ids "
                + (cache.containsKey(coachId) ? "known" : "not known yet") + ")");
    }

    // ---------------------------------------------------------------- our SYNC_DATA

    /**
     * Sends our SYNC_DATA REQUEST: the deliverable pending rows, or the empty close when
     * {@code closeIfEmpty} (two-way syncs only); with nothing to send and no close, sends nothing.
     */
    private void sendSync(boolean closeIfEmpty) {
        String body;
        long seq;
        List<String> sent = new ArrayList<>();
        synchronized (this) {
            long now = clock.getAsLong();
            for (Iterator<InFlight> it = inFlight.values().iterator(); it.hasNext(); ) {
                if (now - it.next().at > IN_FLIGHT_MS) it.remove();
            }
            List<Object> rows = new ArrayList<>();
            for (Pending p : pending) {
                Ids ids = cache.get(p.coachId);
                if (ids == null || isInFlight(p.datauuid)) continue;
                rows.add(resultRow(p, ids));
                sent.add(p.datauuid);
            }
            if (rows.isEmpty() && !closeIfEmpty) {
                body = null;
                seq = 0L;
            } else {
                List<Object> arr = new ArrayList<>();
                arr.add(single("device_info", list(deviceInfo(now, true))));
                arr.add(single("message_info", list(single("action", "SYNC_DATA"))));
                if (!rows.isEmpty()) arr.add(single(T_RESULT, rows));
                body = WatchJson.write(single("SYNC_REQUEST", arr));
                seq = nextSeq();
            }
        }
        if (body == null) {
            log.accept("sync: one-way SYNC_DATA: nothing to deliver, no close");
            return;
        }
        boolean ok = requester.send("DATA", RECEIVER, PHONE_SYNC, DEVICE, seq, body);
        synchronized (this) {
            if (ok) {
                inFlight.put(seq, new InFlight(sent, clock.getAsLong()));
                lastAction = "SYNC_DATA sent";
            } else {
                lastError = "sync request not sent";
            }
        }
        log.accept("sync: watch SYNC_DATA seq=" + seq + " rows=" + sent.size() + " size=" + body.length()
                + (ok ? ": sent" : ": send failed") + (sent.isEmpty() ? " (empty close)" : ""));
    }

    private boolean isInFlight(String uuid) {
        for (InFlight f : inFlight.values()) if (f.uuids.contains(uuid)) return true;
        return false;
    }

    /** One periodization_training_result row; the value types are what the manifest needs. */
    private Map<String, Object> resultRow(Pending p, Ids ids) {
        Map<String, Object> level = new LinkedHashMap<>();
        level.put("currentLevel", p.level);
        level.put("nextLevel", p.level);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("datauuid", p.datauuid);
        r.put("deviceuuid", deviceUuid(deviceId.get()));
        r.put("pkg_name", PKG_NAME);
        r.put("create_time", p.time);
        r.put("update_time", p.time);
        r.put("create_sh_ver", CREATE_SH_VER);
        r.put("modify_sh_ver", CREATE_SH_VER);
        r.put("start_time", p.time);
        r.put("end_time", p.time);
        r.put("time_offset", p.offset);
        r.put("coach_id", p.coachId);
        r.put("program_id", ids.programId);
        r.put("schedule_id", ids.scheduleId);
        r.put("exercise_result_uuid", p.resultUuid);
        r.put("status", STATUS_SKIP);
        r.put("level_test_result", WatchJson.write(level));
        r.put("additional", "{}");
        return r;
    }

    /** First 10 characters of Base64(MD5(device id)), the row source Health+ derives itself. */
    static String deviceUuid(String deviceId) {
        try {
            byte[] md5 = MessageDigest.getInstance("MD5").digest(deviceId.getBytes(StandardCharsets.UTF_8));
            return java.util.Base64.getEncoder().encodeToString(md5).substring(0, 10);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> deviceInfo(long now, boolean withTimes) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("device", WatchState.MODEL_NAME);
        d.put("device_type", 10032L);
        d.put("version", 4.51);
        d.put("last_sync_time", now);
        if (withTimes) {
            d.put("start_time", now);
            d.put("end_time", now);
            d.put("is_last_chunk", Boolean.TRUE);
        }
        return d;
    }

    private String ackBody(String action) {
        Map<String, Object> mi = new LinkedHashMap<>();
        mi.put("action", action);
        mi.put("result", "SUCCESS");
        List<Object> arr = new ArrayList<>();
        arr.add(single("device_info", list(deviceInfo(clock.getAsLong(), false))));
        arr.add(single("message_info", list(mi)));
        return WatchJson.write(single("SYNC_RESPONSE", arr));
    }

    /** Next sequence number of our own counter (kept in the preferences, never below {@link #FIRST_SEQ}). */
    synchronized long nextSeq() {
        long last = 0;
        try {
            String s = store.get(K_SEQ);
            if (s != null) last = Long.parseLong(s);
        } catch (NumberFormatException e) {
            last = 0;
        }
        long next = Math.max(last + 1, FIRST_SEQ);
        if (next >= SEQ_WRAP) next = FIRST_SEQ;
        store.put(K_SEQ, Long.toString(next));
        return next;
    }

    // ---------------------------------------------------------------- phone rows

    /** Reads the schedule rows of the phone's SYNC_DATA into the cache. */
    private synchronized void ingest(List<Object> arr) {
        if (arr == null) return;
        int schedules = 0, learned = 0;
        for (Object o : arr) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = map(o);
            List<Object> sched = asList(m.get(T_SCHEDULE));
            if (sched != null) {
                for (Object r : sched) {
                    schedules++;
                    if (learn(map(r))) learned++;
                }
            }
        }
        if (learned > 0) saveCache();
        log.accept("sync: phone rows schedule=" + schedules + " learned=" + learned
                + " (cached coaches=" + cache.size() + ")");
    }

    private boolean learn(Map<String, Object> row) {
        if (row == null) return false;
        Object cid = row.get("coach_id");
        if (!(cid instanceof String) || ((String) cid).isEmpty()) return false;
        Object blob = row.get("schedule");
        Map<String, Object> sched = blob instanceof Map ? map(blob)
                : blob instanceof String ? WatchJson.parseObject((String) blob) : null;
        Map<String, Object> init = sched == null ? null : map(sched.get("initLevelTest"));
        if (init == null) return false;
        Object pid = init.get("programId"), sid = init.get("scheduleId");
        if (!(pid instanceof String) || !(sid instanceof String) || ((String) pid).isEmpty()
                || ((String) sid).isEmpty()) return false;
        long updated = num(row.get("update_time"));
        Ids old = cache.get(cid);
        if (old != null && updated != 0 && old.updateTime > updated) return false;  // an older row
        cache.put((String) cid, new Ids((String) pid, (String) sid, updated));
        return true;
    }

    // ---------------------------------------------------------------- persistence

    private void load() {
        try {
            Map<String, Object> c = map(parseOrNull(store.get(K_CACHE)));
            if (c != null) {
                for (Map.Entry<String, Object> e : c.entrySet()) {
                    Map<String, Object> v = map(e.getValue());
                    if (v == null || !(v.get("p") instanceof String) || !(v.get("s") instanceof String)) continue;
                    cache.put(e.getKey(), new Ids((String) v.get("p"), (String) v.get("s"), num(v.get("t"))));
                }
            }
            List<Object> p = asList(parseOrNull(store.get(K_PENDING)));
            if (p != null) {
                for (Object o : p) {
                    Map<String, Object> v = map(o);
                    if (v == null || !(v.get("c") instanceof String) || !(v.get("u") instanceof String)
                            || !(v.get("r") instanceof String)) continue;
                    pending.add(new Pending((String) v.get("c"), (String) v.get("u"), (String) v.get("r"),
                            num(v.get("t")), num(v.get("o")), Math.max(1, num(v.get("l")))));
                }
            }
        } catch (RuntimeException e) {
            cache.clear();
            pending.clear();
        }
    }

    private void saveCache() {
        Map<String, Object> c = new LinkedHashMap<>();
        for (Map.Entry<String, Ids> e : cache.entrySet()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("p", e.getValue().programId);
            v.put("s", e.getValue().scheduleId);
            v.put("t", e.getValue().updateTime);
            c.put(e.getKey(), v);
        }
        store.put(K_CACHE, WatchJson.write(c));
    }

    private void savePending() {
        List<Object> l = new ArrayList<>();
        for (Pending p : pending) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("c", p.coachId);
            v.put("u", p.datauuid);
            v.put("r", p.resultUuid);
            v.put("t", p.time);
            v.put("o", p.offset);
            v.put("l", p.level);
            l.add(v);
        }
        store.put(K_PENDING, WatchJson.write(l));
    }

    // ---------------------------------------------------------------- status

    synchronized int pendingCount() { return pending.size(); }

    synchronized int cachedCoachCount() { return cache.size(); }

    /** Counts and result tokens only: no ids, no values. */
    synchronized String status() {
        return "sync pending=" + pending.size() + " cached_coaches=" + cache.size()
                + " last_action=" + lastAction + " last_result=" + lastResult + " last_error=" + lastError;
    }

    // ---------------------------------------------------------------- JSON helpers

    private static Object parseOrNull(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            return WatchJson.parse(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The body's array: the object's {@code wrapper} key, or the bare array. Null when neither. */
    private static List<Object> bodyArray(String body, String wrapper) {
        Object v = parseOrNull(body);
        if (v instanceof Map) v = map(v).get(wrapper);
        return asList(v);
    }

    /** The first object of {@code message_info} in the body array. */
    private static Map<String, Object> messageInfo(List<Object> arr) {
        if (arr == null) return null;
        for (Object o : arr) {
            if (!(o instanceof Map)) continue;
            List<Object> l = asList(map(o).get("message_info"));
            if (l != null && !l.isEmpty() && l.get(0) instanceof Map) return map(l.get(0));
        }
        return null;
    }

    /** Entries of {@code unknown_data} in the message info or at the top of the body array. */
    private static int unknownCount(List<Object> arr, Map<String, Object> info) {
        int n = 0;
        List<Object> l = info == null ? null : asList(info.get("unknown_data"));
        if (l != null) n += l.size();
        if (arr != null) {
            for (Object o : arr) {
                List<Object> u = o instanceof Map ? asList(map(o).get("unknown_data")) : null;
                if (u != null) n += u.size();
            }
        }
        return n;
    }

    /** A short upper-case token for logs; anything else becomes {@code other} (no values leak). */
    private static String token(Object o) {
        if (!(o instanceof String)) return "none";
        String s = (String) o;
        return s.matches("[A-Z_]{1,32}") ? s : "other";
    }

    private static long num(Object o) { return o instanceof Number ? ((Number) o).longValue() : 0L; }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) { return o instanceof Map ? (Map<String, Object>) o : null; }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) { return o instanceof List ? (List<Object>) o : null; }

    private static List<Object> list(Object o) {
        List<Object> l = new ArrayList<>();
        l.add(o);
        return l;
    }

    private static Map<String, Object> single(String k, Object v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(k, v);
        return m;
    }
}
