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
        System.exit(k.finish());
    }
}
