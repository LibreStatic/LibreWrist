package shminterop.shmbridge.phone;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import shminterop.shmbridge.common.TestKit;

/**
 * Host (JVM) tests of the watch link logic: {@link WatchState} (capability, ids, MAC),
 * {@link WatchEnvelope} (parse, response) and {@link WatchDispatcher} (routing). The Android glue
 * ({@code ShealthWatch}, {@code WatchOutReceiver}) is not covered here.
 */
public final class WatchLinkTest {

    static final class MemStore implements WatchState.Store {
        final Map<String, String> m = new HashMap<>();
        @Override public String get(String key) { return m.get(key); }
        @Override public void put(String key, String value) { m.put(key, value); }
    }

    static WatchState state(MemStore s) {
        int[] n = {0};
        return new WatchState(s, () -> "id-" + (++n[0]));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Object o) { return (Map<String, Object>) o; }

    static String gzipB64(String text) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bo)) { gz.write(text.getBytes(StandardCharsets.UTF_8)); }
        return java.util.Base64.getEncoder().encodeToString(bo.toByteArray());
    }

    static String request(String receiver, long seq, String body) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("message", "REQUEST");
        m.put("type", "DATA");
        m.put("sender", "app.sender");
        m.put("receiver", receiver);
        m.put("sequence_num", seq);
        m.put("version", 5.03);
        m.put("source_node", "node-a");
        m.put("destination_node", "");
        m.put("body", body);
        return WatchJson.write(m);
    }

    static final class Rig implements WatchDispatcher.Sink, WatchDispatcher.Identity {
        final List<String> sent = new ArrayList<>();
        final List<String> logs = new ArrayList<>();
        int capabilitySends;
        final WatchDispatcher d = new WatchDispatcher(this, this, logs::add);
        @Override public boolean send(String path, String json) { sent.add(path + " " + json); return true; }
        @Override public String deviceId() { return "dev-1"; }
        @Override public String healthPackage() { return "pkg.shealth"; }
        @Override public boolean sendCapability(String reason) { capabilitySends++; return true; }
    }

    // ---- sync helpers

    static final String SYNC_RCV = WatchSyncHandler.RECEIVER;
    static final String T_SCHED = WatchSyncHandler.T_SCHEDULE;

    /** Handler rig: fixed clock, counting uuids, fixed time zone offset. */
    static final class SyncRig {
        final Rig rig = new Rig();
        final MemStore store;
        final long[] now = {1_766_000_000_000L};
        final int[] uuid = {0};
        WatchSyncHandler h;
        SyncRig(MemStore store) {
            this.store = store;
            h = make();
            rig.d.register(SYNC_RCV, h);
        }
        WatchSyncHandler make() {
            return new WatchSyncHandler(store, rig.logs::add, rig.d::sendRequest, () -> "dev-1",
                    () -> now[0], t -> 3_600_000L,
                    () -> String.format("00000000-0000-0000-0000-%012d", ++uuid[0]));
        }
        void phone(long seq, String action, Object... rows) {
            rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, request(SYNC_RCV, seq, phoneBody(action, rows)), (int) seq);
        }
        void skip(String coachId, long level) {
            String b = "{\"command\":\"update\",\"message_type\":\"SKIP_LEVEL_TEST\",\"coachId\":\"" + coachId
                    + "\",\"level\":" + level + "}";
            RunningCoachHandler rc = new RunningCoachHandler(rig.logs::add, h);
            WatchDispatcher d2 = rig.d;
            if (!d2.hasHandler(RunningCoachHandler.RECEIVER)) d2.register(RunningCoachHandler.RECEIVER, rc);
            d2.dispatch(WatchDispatcher.PATH_MESSAGE, request(RunningCoachHandler.RECEIVER, 5, b), 5);
        }
        void response(long seq, String result, String extra) {
            String body = "{\"SYNC_RESPONSE\":[{\"device_info\":[{\"device\":\"x\"}]},{\"message_info\":[{\"action\":\"SYNC_DATA\","
                    + "\"result\":\"" + result + "\"" + extra + "}]}]}";
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("message", "RESPONSE");
            m.put("type", "DATA");
            m.put("sender", WatchSyncHandler.PHONE_SYNC);
            m.put("receiver", SYNC_RCV);
            m.put("sequence_num", seq);
            m.put("body", body);
            rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, WatchJson.write(m), (int) seq);
        }
        /** Envelope of the n-th message sent (0-based). */
        Map<String, Object> sentEnv(int n) {
            String s = rig.sent.get(n);
            return obj(WatchJson.parse(s.substring(WatchDispatcher.PATH_MESSAGE.length() + 1)));
        }
        List<Object> sentArray(int n) {
            return asList(obj(WatchJson.parse((String) sentEnv(n).get("body"))).values().iterator().next());
        }
    }

    @SuppressWarnings("unchecked")
    static List<Object> asList(Object o) { return (List<Object>) o; }

    static String phoneBody(String action, Object... rows) {
        List<Object> arr = new ArrayList<>();
        Map<String, Object> di = new java.util.LinkedHashMap<>();
        di.put("device", "Phone");
        di.put("device_type", 0L);
        di.put("version", 4.51);
        di.put("last_sync_time", 1L);
        arr.add(one("device_info", java.util.Collections.singletonList(di)));
        arr.add(one("message_info", java.util.Collections.singletonList(one("action", action))));
        for (Object r : rows) arr.add(r);
        return WatchJson.write(one("SYNC_REQUEST", arr));
    }

    static Map<String, Object> one(String k, Object v) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put(k, v);
        return m;
    }

    /** A phone schedule row table object: coach, init test ids, update time. */
    static Object scheduleRows(String coach, String prog, String sched, long updateTime) {
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("coach_id", coach);
        row.put("update_time", updateTime);
        row.put("schedule", "{\"name\":\"n\",\"initLevelTest\":{\"programId\":\"" + prog
                + "\",\"scheduleId\":\"" + sched + "\"},\"schedules\":[]}");
        return one(T_SCHED, java.util.Collections.singletonList(row));
    }

    static Map<String, Object> firstRow(SyncRig s, int n) {
        for (Object o : s.sentArray(n)) {
            Map<String, Object> m = obj(o);
            if (m.containsKey(WatchSyncHandler.T_RESULT)) return obj(asList(m.get(WatchSyncHandler.T_RESULT)).get(0));
        }
        return null;
    }

    static int rowCount(SyncRig s, int n) {
        for (Object o : s.sentArray(n)) {
            Map<String, Object> m = obj(o);
            if (m.containsKey(WatchSyncHandler.T_RESULT)) return asList(m.get(WatchSyncHandler.T_RESULT)).size();
        }
        return 0;
    }

    public static void main(String[] args) {
        TestKit k = new TestKit("WatchLinkTest");

        k.run("json round trip", () -> {
            String t = "{\"a\":[1,2.5,\"x\\\"y\\n\",true,null],\"b\":{\"c\":-3}}";
            Object v = WatchJson.parse(t);
            eq(t, WatchJson.write(v), "round trip");
            check(WatchJson.parseObject("[1]") == null, "array is not an object");
            check(WatchJson.parseObject("{bad") == null, "malformed");
            eq("é", obj(WatchJson.parse("{\"k\":\"\\u00e9\"}")).get("k"), "unicode escape");
        });

        k.run("capability: keys and values", () -> {
            MemStore s = new MemStore();
            WatchState w = state(s);
            check(w.rememberMac("aa:bb:cc:dd:ee:0f"), "mac stored");
            Map<String, Object> c = obj(WatchJson.parse(w.capabilityJson("My Watch")));
            eq("com.samsung.shealth.RESPONSE_CAPABILITY", c.get("capability_type"), "capability_type");
            eq(4.51, c.get("protocol_version"), "protocol_version");
            eq(10032L, c.get("device_type"), "device_type");
            eq(40001L, c.get("device_category"), "device_category");
            eq("AA:BB:CC:DD:EE:0F", c.get("bluetooth_address"), "mac upper-case");
            eq("My Watch", c.get("bluetooth_name"), "bluetooth_name");
            eq("Galaxy Watch", c.get("model_name"), "model_name is fixed");
            eq(Boolean.TRUE, c.get("data_sync_support"), "data_sync_support");
            check(!String.valueOf(c.get("device_id")).isEmpty(), "device_id");
            check(!String.valueOf(c.get("connection_id")).isEmpty(), "connection_id");
            Map<String, Object> wm = obj(c.get("wearable_message"));
            eq(Boolean.TRUE, wm.get("message_support"), "message_support");
            eq(5.03, wm.get("message_version"), "message_version");
            eq(Boolean.FALSE, wm.get("message_compression"), "message_compression");
            Map<String, Object> sp = obj(obj(c.get("tracker_feature")).get("sport"));
            eq(1L, sp.get("remote_control_version"), "remote_control_version");
            eq("wear_os", obj(c.get("config")).get("os"), "config os");
            Map<String, Object> p = obj(sp.get("periodization_training"));
            eq("[1002]", String.valueOf(p.get("supported_types")), "supported_types");
            eq("Galaxy Watch", obj(WatchJson.parse(w.capabilityJson(null))).get("bluetooth_name"), "default bt name");
        });

        k.run("ids are stable across instances", () -> {
            MemStore s = new MemStore();
            WatchState a = state(s);
            a.rememberMac("AA:BB:CC:DD:EE:01");
            String dev = a.deviceId(), con = a.connectionId();
            check(!dev.equals(con), "distinct ids");
            WatchState b = state(s);  // a new instance over the same storage
            eq(dev, b.deviceId(), "device id");
            eq(con, b.connectionId(), "connection id");
            eq("AA:BB:CC:DD:EE:01", b.mac(), "mac persisted");
            eq(a.capabilityJson("x"), b.capabilityJson("x"), "same capability");
        });

        k.run("no registration without a MAC", () -> {
            WatchState w = state(new MemStore());
            check(w.capabilityJson("x") == null, "no mac, no capability");
            check(!w.rememberMac(null), "null mac");
            check(!w.rememberMac("not a mac"), "garbage mac");
            check(!w.rememberMac("00:00:00:00:00:00"), "all-zero mac");
            check(w.capabilityJson("x") == null, "still none");
            check(w.rememberMac(" aa:bb:cc:dd:ee:ff "), "valid mac");
            check(w.capabilityJson("x") != null, "now registered");
        });

        k.run("envelope: plain parse", () -> {
            WatchEnvelope e = WatchEnvelope.parse(request("coach.rcv", 77, "{\"x\":1}"), 5);
            eq("REQUEST", e.message, "message");
            eq("DATA", e.type, "type");
            eq("app.sender", e.sender, "sender");
            eq("coach.rcv", e.receiver, "receiver");
            eq(77L, e.sequence, "sequence");
            eq("node-a", e.sourceNode, "source_node");
            eq("{\"x\":1}", e.body, "body");
            eq(9L, WatchEnvelope.parse("{\"receiver\":\"r\"}", 9).sequence, "seq fallback");
            check(WatchEnvelope.parse("nope", 1) == null, "unreadable");
        });

        k.run("envelope: gzip+base64 body", () -> {
            String inner = "{\"coachId\":\"c\",\"message\":\"skip_level_test\"}";
            WatchEnvelope e = WatchEnvelope.parse(request("r", 1, gzipB64(inner)), 0);
            eq(inner, e.body, "inflated body");
            eq("plain text", WatchEnvelope.decodeBody("plain text"), "non-base64 text unchanged");
            eq("QUJD", WatchEnvelope.decodeBody("QUJD"), "base64 without gzip unchanged");
        });

        k.run("envelope: response", () -> {
            WatchEnvelope req = WatchEnvelope.parse(request("watch.side", 123456789L, "{}"), 0);
            Map<String, Object> r = obj(WatchJson.parse(WatchEnvelope.response(req, null, "{\"ok\":true}", "dev-1", "pkg.shealth")));
            eq("RESPONSE", r.get("message"), "message");
            eq(123456789L, r.get("sequence_num"), "sequence echoed");
            eq("DATA", r.get("type"), "type echoed");
            eq("watch.side", r.get("sender"), "sender is the request's receiver");
            eq("app.sender", r.get("receiver"), "receiver is the request's sender");
            eq(5.03, r.get("version"), "version");
            eq("dev-1", r.get("source_node"), "source_node");
            eq("pkg.shealth", r.get("destination_node"), "destination_node");
            eq("{\"ok\":true}", r.get("body"), "body");
            eq("OTHER", obj(WatchJson.parse(WatchEnvelope.response(req, "OTHER", "", "d", ""))).get("type"), "type override");
        });

        k.run("dispatch: registered handler replies", () -> {
            Rig rig = new Rig();
            List<WatchEnvelope> seen = new ArrayList<>();
            rig.d.register("coach.rcv", (env, rep) -> { seen.add(env); return rep.reply("{\"result\":\"success\"}"); });
            eq(WatchDispatcher.Outcome.HANDLED, rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, request("coach.rcv", 42, "{}"), 42), "outcome");
            eq(1, seen.size(), "handler called once");
            eq(1, rig.sent.size(), "one reply");
            check(rig.sent.get(0).startsWith(WatchDispatcher.PATH_MESSAGE + " "), "reply path");
            Map<String, Object> r = obj(WatchJson.parse(rig.sent.get(0).substring(WatchDispatcher.PATH_MESSAGE.length() + 1)));
            eq(42L, r.get("sequence_num"), "seq echoed");
            eq("app.sender", r.get("receiver"), "swapped");
        });

        k.run("dispatch: default drop logs no values", () -> {
            Rig rig = new Rig();
            String body = "{\"secret\":\"hunter2\"}";
            eq(WatchDispatcher.Outcome.DROPPED, rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, request("nobody", 7, body), 7), "dropped");
            check(rig.sent.isEmpty(), "nothing sent");
            String log = String.join("\n", rig.logs);
            check(log.contains("receiver=nobody") && log.contains("seq=7") && log.contains("body=" + body.length() + "B"), "log has metadata: " + log);
            check(!log.contains("hunter2"), "log has no body values");
        });

        k.run("dispatch: handler that declines or throws falls through", () -> {
            Rig rig = new Rig();
            rig.d.register("r", (env, rep) -> false);
            rig.d.register("r", (env, rep) -> { throw new IllegalStateException("boom"); });
            eq(WatchDispatcher.Outcome.DROPPED, rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, request("r", 1, ""), 1), "dropped");
            rig.d.register("r", (env, rep) -> true);
            eq(WatchDispatcher.Outcome.HANDLED, rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, request("r", 2, ""), 2), "third handles");
        });

        k.run("dispatch: other paths and bad input", () -> {
            Rig rig = new Rig();
            eq(WatchDispatcher.Outcome.IGNORED, rig.d.dispatch("/samsung_health/restricted", "{}", 1), "restricted");
            eq(WatchDispatcher.Outcome.BAD, rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, "garbage", 2), "garbage");
            eq(WatchDispatcher.Outcome.BAD, rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, null, 3), "null json");
            eq(WatchDispatcher.Outcome.IGNORED, rig.d.dispatch(null, null, 4), "null path");
            eq(WatchDispatcher.Outcome.DROPPED, rig.d.dispatch(WatchDispatcher.PATH_CAPABILITY, "{\"capability_type\":\"RESPONSE\"}", 5), "capability response dropped");
            eq(0, rig.capabilitySends, "no capability sent yet");
            eq(WatchDispatcher.Outcome.CAPABILITY_ANSWERED,
                    rig.d.dispatch(WatchDispatcher.PATH_CAPABILITY, "{\"capability_type\":\"com.samsung.shealth.REQUEST_CAPABILITY\"}", 6), "capability request");
            eq(1, rig.capabilitySends, "capability answered");
            check(rig.sent.isEmpty(), "dispatcher itself sent nothing");
        });

        k.run("running coach: skip_level_test is answered", () -> {
            Rig rig = new Rig();
            rig.d.register(RunningCoachHandler.RECEIVER, new RunningCoachHandler(rig.logs::add));
            String body = "{\"command\":\"update\",\"message_type\":\"SKIP_LEVEL_TEST\",\"coachId\":\"c-123\"}";
            eq(WatchDispatcher.Outcome.HANDLED, rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, request(RunningCoachHandler.RECEIVER, 9, body), 9), "handled");
            eq(1, rig.sent.size(), "one reply");
            Map<String, Object> r = obj(WatchJson.parse(rig.sent.get(0).substring(WatchDispatcher.PATH_MESSAGE.length() + 1)));
            eq("RESPONSE", r.get("message"), "message");
            eq(9L, r.get("sequence_num"), "seq echoed");
            Map<String, Object> b = obj(WatchJson.parse((String) r.get("body")));
            eq("[coachId, message, result]", String.valueOf(b.keySet()), "body keys");
            eq("c-123", b.get("coachId"), "coachId echoed");
            eq("skip_level_test", b.get("message"), "message");
            eq("success", b.get("result"), "result");
            check(!String.join("\n", rig.logs).contains("c-123"), "log has no values");
        });
        k.run("running coach: start is consumed without a reply", () -> {
            Rig rig = new Rig();
            rig.d.register(RunningCoachHandler.RECEIVER, new RunningCoachHandler(rig.logs::add));
            String body = "{\"command\":\"start\",\"exercise_type\":1002,\"coachId\":\"c-123\",\"level\":3,\"sessionNum\":2,\"message_type\":\"REMOTE_CONTROL\"}";
            eq(WatchDispatcher.Outcome.HANDLED, rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, request(RunningCoachHandler.RECEIVER, 10, body), 10), "handled");
            check(rig.sent.isEmpty(), "no reply");
            check(!String.join("\n", rig.logs).contains("c-123"), "log has no values");
        });
        k.run("running coach: unknown command falls through", () -> {
            Rig rig = new Rig();
            rig.d.register(RunningCoachHandler.RECEIVER, new RunningCoachHandler(rig.logs::add));
            for (String body : new String[] {"{\"command\":\"stop\",\"message_type\":\"remote_control\"}",
                    "{\"command\":\"update\",\"message_type\":\"other\"}", "not json", ""}) {
                eq(WatchDispatcher.Outcome.DROPPED, rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, request(RunningCoachHandler.RECEIVER, 11, body), 11), "dropped: " + body);
            }
            check(rig.sent.isEmpty(), "nothing sent");
        });

        // ------------------------------------------------------------ data sync

        k.run("capability: schedule table only for the phone's SYNC_DATA", () -> {
            WatchState w = state(new MemStore());
            w.rememberMac("AA:BB:CC:DD:EE:01");
            Map<String, Object> c = obj(WatchJson.parse(w.capabilityJson("x")));
            String want = "{\"com.samsung.shealth.exercise.periodization_training_schedule\":{\"duration\":30}}";
            eq(want, WatchJson.write(c.get("request_data_manifest")), "request_data_manifest");
            eq(want, WatchJson.write(c.get("2way_data")), "2way_data");
            eq(4.51, c.get("protocol_version"), "protocol_version kept");
            eq(Boolean.TRUE, c.get("data_sync_support"), "data_sync_support kept");
        });

        k.run("envelope: watch-initiated request has device and our node", () -> {
            Map<String, Object> r = obj(WatchJson.parse(WatchEnvelope.request("DATA", "a", "b", "10032", 1000001L, "{}", "dev-1", "pkg.shealth")));
            eq("REQUEST", r.get("message"), "message");
            eq("10032", r.get("device"), "device");
            eq(1000001L, r.get("sequence_num"), "seq");
            eq("dev-1", r.get("source_node"), "source_node");
            eq("pkg.shealth", r.get("destination_node"), "destination_node");
            eq("10032", WatchEnvelope.parse(WatchJson.write(r), 0).device, "device parsed");
        });

        k.run("sync: REQUEST_DATA is acked with the same seq and action, nothing else sent", () -> {
            SyncRig s = new SyncRig(new MemStore());
            s.phone(4, "REQUEST_DATA");
            eq(1, s.rig.sent.size(), "one ack only");
            Map<String, Object> e = s.sentEnv(0);
            eq("RESPONSE", e.get("message"), "message");
            eq(4L, e.get("sequence_num"), "seq echoed");
            eq("DATA", e.get("type"), "type");
            eq(WatchSyncHandler.RECEIVER, e.get("sender"), "sender");
            Map<String, Object> b = obj(WatchJson.parse((String) e.get("body")));
            eq("[SYNC_RESPONSE]", String.valueOf(b.keySet()), "wrapper");
            List<Object> arr = asList(b.get("SYNC_RESPONSE"));
            Map<String, Object> di = obj(asList(obj(arr.get(0)).get("device_info")).get(0));
            eq("Galaxy Watch", di.get("device"), "device");
            eq(10032L, di.get("device_type"), "device_type");
            eq(4.51, di.get("version"), "version");
            eq(s.now[0], di.get("last_sync_time"), "last_sync_time");
            Map<String, Object> mi = obj(asList(obj(arr.get(1)).get("message_info")).get(0));
            eq("REQUEST_DATA", mi.get("action"), "action echoed");
            eq("SUCCESS", mi.get("result"), "result");
        });

        k.run("sync: two-way SYNC_DATA is acked, then the watch closes with an empty SYNC_DATA", () -> {
            SyncRig s = new SyncRig(new MemStore());
            s.phone(4, "REQUEST_DATA");
            s.rig.sent.clear();
            s.phone(5, "SYNC_DATA");
            eq(2, s.rig.sent.size(), "ack and request");
            Map<String, Object> ack = s.sentEnv(0);
            eq(5L, ack.get("sequence_num"), "ack seq");
            check(((String) ack.get("body")).contains("\"action\":\"SYNC_DATA\",\"result\":\"SUCCESS\""), "ack action and result");
            Map<String, Object> rq = s.sentEnv(1);
            eq("REQUEST", rq.get("message"), "message");
            eq("DATA", rq.get("type"), "type");
            eq(WatchSyncHandler.RECEIVER, rq.get("sender"), "sender");
            eq(WatchSyncHandler.PHONE_SYNC, rq.get("receiver"), "receiver");
            eq("10032", rq.get("device"), "device");
            eq("dev-1", rq.get("source_node"), "source_node");
            eq("pkg.shealth", rq.get("destination_node"), "destination_node");
            eq(5.03, rq.get("version"), "version");
            List<Object> arr = s.sentArray(1);
            eq(2, arr.size(), "device_info and message_info only");
            Map<String, Object> di = obj(asList(obj(arr.get(0)).get("device_info")).get(0));
            eq(Boolean.TRUE, di.get("is_last_chunk"), "is_last_chunk");
            eq(s.now[0], di.get("start_time"), "start_time");
            eq(s.now[0], di.get("end_time"), "end_time");
            eq(s.now[0], di.get("last_sync_time"), "last_sync_time");
            eq("SYNC_DATA", obj(asList(obj(arr.get(1)).get("message_info")).get(0)).get("action"), "action");
        });

        k.run("sync: one-way SYNC_DATA (no REQUEST_DATA before it) is acked, no empty close", () -> {
            SyncRig s = new SyncRig(new MemStore());
            s.phone(5, "SYNC_DATA");
            eq(1, s.rig.sent.size(), "ack only");
            s.phone(6, "REQUEST_DATA");
            s.phone(7, "SYNC_DATA");
            s.phone(8, "SYNC_DATA");
            eq(5, s.rig.sent.size(), "three acks, one close for the two-way sync, nothing for the one-way");
        });

        k.run("sync: other actions and bodies are declined", () -> {
            SyncRig s = new SyncRig(new MemStore());
            s.phone(1, "CHECK_STATUS");
            s.rig.d.dispatch(WatchDispatcher.PATH_MESSAGE, request(SYNC_RCV, 2, "not json"), 2);
            check(s.rig.sent.isEmpty(), "nothing sent");
        });

        k.run("sync: schedule rows are cached per coach, kept in the preferences, newest wins", () -> {
            MemStore st = new MemStore();
            SyncRig s = new SyncRig(st);
            s.phone(6, "SYNC_DATA", scheduleRows("coach-a", "prog-a", "sched-a", 100),
                    scheduleRows("coach-b", "prog-b", "sched-b", 100));
            eq(2, s.h.cachedCoachCount(), "two coaches");
            s.phone(7, "SYNC_DATA", scheduleRows("coach-a", "prog-old", "sched-old", 50));  // older row
            s.phone(8, "SYNC_DATA", scheduleRows("coach-b", "prog-b2", "sched-b2", 200));   // newer row
            WatchSyncHandler again = s.make();  // restart over the same preferences
            eq(2, again.cachedCoachCount(), "cache survives a restart");
            s.h.onSkip("coach-a", 3);
            s.h.onSkip("coach-b", 3);
            s.rig.sent.clear();
            s.phone(9, "SYNC_DATA");
            Map<String, Object> row = null;
            int n = 0;
            for (Object o : s.sentArray(1)) {
                Map<String, Object> m = obj(o);
                if (m.containsKey(WatchSyncHandler.T_RESULT)) {
                    n = asList(m.get(WatchSyncHandler.T_RESULT)).size();
                    for (Object r : asList(m.get(WatchSyncHandler.T_RESULT))) {
                        Map<String, Object> rr = obj(r);
                        if ("coach-a".equals(rr.get("coach_id"))) eq("sched-a", rr.get("schedule_id"), "older row ignored");
                        if ("coach-b".equals(rr.get("coach_id"))) eq("sched-b2", rr.get("schedule_id"), "newer row wins");
                    }
                }
            }
            eq(2, n, "both rows delivered");
        });

        k.run("sync: skip queues a SKIP row; it waits for ids, then goes out with exact column types", () -> {
            MemStore st = new MemStore();
            SyncRig s = new SyncRig(st);
            s.skip("coach-1", 4);
            eq(1, s.h.pendingCount(), "row queued");
            eq(1, s.rig.sent.size(), "skip reply only");
            s.rig.sent.clear();
            s.phone(10, "REQUEST_DATA");
            s.phone(11, "SYNC_DATA");  // no ids yet
            eq(3, s.rig.sent.size(), "two acks and an empty close");
            eq(0, rowCount(s, 2), "no row without ids");
            eq(1, s.h.pendingCount(), "row kept");
            s.rig.sent.clear();
            s.now[0] += 5000;
            s.phone(12, "SYNC_DATA", scheduleRows("coach-1", "prog-1", "sched-1", 1));
            eq(2, s.rig.sent.size(), "ack and request");
            eq(1, rowCount(s, 1), "row delivered");
            Map<String, Object> r = firstRow(s, 1);
            String keys = String.valueOf(r.keySet());
            eq("[datauuid, deviceuuid, pkg_name, create_time, update_time, create_sh_ver, modify_sh_ver, start_time, end_time,"
                    + " time_offset, coach_id, program_id, schedule_id, exercise_result_uuid, status, level_test_result, additional]", keys, "columns");
            long created = 1_766_000_000_000L;
            eq("00000000-0000-0000-0000-000000000001", r.get("datauuid"), "datauuid");
            eq(36, ((String) r.get("datauuid")).length(), "datauuid length");
            eq("00000000-0000-0000-0000-000000000002", r.get("exercise_result_uuid"), "exercise_result_uuid");
            eq(WatchSyncHandler.deviceUuid("dev-1"), r.get("deviceuuid"), "deviceuuid");
            eq(10, ((String) r.get("deviceuuid")).length(), "deviceuuid length");
            eq(WatchSyncHandler.PKG_NAME, r.get("pkg_name"), "pkg_name");
            for (String c : new String[] {"create_time", "update_time", "start_time", "end_time"}) eq(created, r.get(c), c + " is the skip time, a long");
            eq(1L, r.get("create_sh_ver"), "create_sh_ver long");
            eq(1L, r.get("modify_sh_ver"), "modify_sh_ver long");
            eq(3_600_000L, r.get("time_offset"), "time_offset long");
            eq("coach-1", r.get("coach_id"), "coach_id");
            eq("prog-1", r.get("program_id"), "program_id");
            eq("sched-1", r.get("schedule_id"), "schedule_id");
            eq(2L, r.get("status"), "status is the SKIP ordinal, an integer");
            check(r.get("status") instanceof Long, "status is a number");
            check(r.get("level_test_result") instanceof String, "level_test_result is a string");
            eq("{\"currentLevel\":4,\"nextLevel\":4}", r.get("level_test_result"), "level_test_result");
            eq("{}", r.get("additional"), "additional is a string");
            // retried before the answer: the row is in flight, not sent twice
            s.phone(13, "SYNC_DATA");
            eq(3, s.rig.sent.size(), "ack only: the row in flight is not repeated, no close");
            eq(1, s.h.pendingCount(), "still pending until the answer");
        });

        k.run("sync: delivered rows are cleared on SUCCESS only", () -> {
            MemStore st = new MemStore();
            SyncRig s = new SyncRig(st);
            s.phone(1, "SYNC_DATA", scheduleRows("c", "p", "s", 1));
            s.skip("c", 1);
            s.rig.sent.clear();
            s.phone(2, "SYNC_DATA");
            long seq1 = (Long) s.sentEnv(1).get("sequence_num");
            s.response(seq1, "VALIDATION_ERROR", ",\"unknown_data\":[{\"type\":\"t\",\"field\":[\"f\"]}]");
            eq(1, s.h.pendingCount(), "kept after an error");
            check(s.h.status().contains("last_result=VALIDATION_ERROR") && s.h.status().contains("last_error=VALIDATION_ERROR"), "status: " + s.h.status());
            check(String.join("\n", s.rig.logs).contains("unknown_data=1"), "unknown_data counted");
            s.rig.sent.clear();
            s.phone(3, "SYNC_DATA");
            eq(1, rowCount(s, 1), "sent again after the error");
            long seq2 = (Long) s.sentEnv(1).get("sequence_num");
            check(seq2 > seq1, "new seq");
            s.response(seq2, "SUCCESS", "");
            eq(0, s.h.pendingCount(), "cleared on SUCCESS");
            check(s.h.status().contains("last_result=SUCCESS"), "status: " + s.h.status());
            eq(0, new SyncRig(st).h.pendingCount(), "cleared in the preferences too");
            s.rig.sent.clear();
            s.phone(4, "SYNC_DATA");
            eq(1, s.rig.sent.size(), "ack only: nothing left to send");
        });

        k.run("sync: pending rows survive a restart", () -> {
            MemStore st = new MemStore();
            SyncRig a = new SyncRig(st);
            a.skip("c9", 2);
            SyncRig b = new SyncRig(st);
            eq(1, b.h.pendingCount(), "pending reloaded");
            b.phone(1, "SYNC_DATA", scheduleRows("c9", "p", "s", 1));
            eq(1, rowCount(b, 1), "delivered after the restart");
        });

        k.run("sync: a response nobody asked for is ignored", () -> {
            SyncRig s = new SyncRig(new MemStore());
            s.skip("c", 1);
            s.response(42, "SUCCESS", "");
            eq(1, s.h.pendingCount(), "nothing cleared");
        });

        k.run("sync: our seq counter starts at 1,000,000, grows and survives restarts", () -> {
            MemStore st = new MemStore();
            SyncRig s = new SyncRig(st);
            s.phone(2, "REQUEST_DATA");
            s.phone(3, "SYNC_DATA");
            s.phone(4, "REQUEST_DATA");
            s.phone(5, "SYNC_DATA");
            eq(1_000_000L, s.sentEnv(2).get("sequence_num"), "first");
            eq(1_000_001L, s.sentEnv(5).get("sequence_num"), "second");
            eq(3L, s.sentEnv(1).get("sequence_num"), "acks keep the phone's seq");
            check(s.make().nextSeq() == 1_000_002L, "counter persisted");
        });

        k.run("sync: logs and status carry no values", () -> {
            SyncRig s = new SyncRig(new MemStore());
            s.skip("coach-secret", 7);
            s.phone(1, "SYNC_DATA", scheduleRows("coach-secret", "prog-secret", "sched-secret", 1));
            s.response(1_000_000L, "SYNC-secret-result", "");
            String all = String.join("\n", s.rig.logs) + "\n" + s.h.status();
            for (String v : new String[] {"coach-secret", "prog-secret", "sched-secret", "dev-1", "secret"}) {
                check(!all.contains(v), "no '" + v + "' in logs: " + all);
            }
            check(all.contains("sync: watch SYNC_DATA seq=1000000 rows=1"), "counts are logged: " + all);
        });

        System.exit(k.finish());
    }
}
