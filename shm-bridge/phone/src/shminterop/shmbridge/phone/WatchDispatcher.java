package shminterop.shmbridge.phone;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Routes the messages Health+ sends to the emulated watch (docs/shealth-watch-link.md). Pure Java:
 * the Android side supplies the {@link Sink} and the log.
 *
 * <p>Wearable messages go to the handlers registered for the envelope's {@code receiver}; a
 * message nobody handles is logged (receiver, type, sequence number and body size only, never
 * values) and dropped. A capability request is answered with our capability; any other path is
 * logged and dropped.</p>
 */
final class WatchDispatcher {

    static final String PATH_CAPABILITY = "/samsung_health/capability";
    static final String PATH_MESSAGE = "/samsung_health/wearable_message";

    /** Where replies go: a {@code WATCH_IN} broadcast in the app. */
    interface Sink {
        boolean send(String path, String json);
    }

    /** Provides what a response and a capability answer need. */
    interface Identity {
        /** Our {@code device_id} (the response's {@code source_node}). */
        String deviceId();
        /** Health+ package name, the response's {@code destination_node}. */
        String healthPackage();
        /** Sends our capability again (a request asked for it); false when it cannot be sent. */
        boolean sendCapability(String reason);
    }

    /** What happened to one message, for logs and tests. */
    enum Outcome { HANDLED, DROPPED, CAPABILITY_ANSWERED, IGNORED, BAD }

    private final Map<String, List<WatchMessageHandler>> handlers = new ConcurrentHashMap<>();
    private final Sink sink;
    private final Identity identity;
    private final Consumer<String> log;

    WatchDispatcher(Sink sink, Identity identity, Consumer<String> log) {
        this.sink = sink;
        this.identity = identity;
        this.log = log;
    }

    /** Adds a handler for the messages whose envelope {@code receiver} equals {@code receiver}. */
    void register(String receiver, WatchMessageHandler handler) {
        handlers.computeIfAbsent(receiver, k -> new CopyOnWriteArrayList<>()).add(handler);
    }

    boolean hasHandler(String receiver) {
        List<WatchMessageHandler> l = handlers.get(receiver);
        return l != null && !l.isEmpty();
    }

    /**
     * Sends a watch-initiated REQUEST (see {@link WatchEnvelope#request}); {@code source_node} is
     * our {@code device_id}, {@code destination_node} the Health+ package. False when the sink
     * could not send it.
     */
    boolean sendRequest(String type, String sender, String receiver, String device, long seq, String body) {
        return sink.send(PATH_MESSAGE, WatchEnvelope.request(type, sender, receiver, device, seq, body,
                identity.deviceId(), identity.healthPackage()));
    }

    /** Handles one outbound message of Health+. Never throws. */
    Outcome dispatch(String path, String json, int seq) {
        try {
            return dispatch0(path == null ? "" : path, json == null ? "" : json, seq);
        } catch (RuntimeException e) {
            log.accept("dispatch failed: " + e.getClass().getSimpleName());
            return Outcome.BAD;
        }
    }

    private Outcome dispatch0(String path, String json, int seq) {
        if (PATH_MESSAGE.equals(path)) return message(json, seq);
        if (PATH_CAPABILITY.equals(path)) {
            java.util.Map<String, Object> o = WatchJson.parseObject(json);
            Object t = o == null ? null : o.get("capability_type");
            if (t instanceof String && ((String) t).toUpperCase(java.util.Locale.ROOT).contains("REQUEST")) {
                boolean ok = identity.sendCapability("capability request");
                log.accept("capability request seq=" + seq + (ok ? ": answered" : ": not answered"));
                return ok ? Outcome.CAPABILITY_ANSWERED : Outcome.DROPPED;
            }
            log.accept("capability message seq=" + seq + " size=" + json.length() + ": dropped");
            return Outcome.DROPPED;
        }
        log.accept("path " + path + " seq=" + seq + " size=" + json.length() + ": dropped");
        return Outcome.IGNORED;
    }

    private Outcome message(String json, int seq) {
        final WatchEnvelope env = WatchEnvelope.parse(json, seq);
        if (env == null) {
            log.accept("message seq=" + seq + " size=" + json.length() + ": unreadable, dropped");
            return Outcome.BAD;
        }
        List<WatchMessageHandler> l = handlers.get(env.receiver);
        if (l != null) {
            WatchReplier replier = new WatchReplier() {
                @Override public boolean reply(String body) { return reply(null, body); }
                @Override public boolean reply(String type, String body) {
                    return sink.send(PATH_MESSAGE, WatchEnvelope.response(env, type, body,
                            identity.deviceId(), identity.healthPackage()));
                }
            };
            for (WatchMessageHandler h : l) {
                boolean handled;
                try {
                    handled = h.handle(env, replier);
                } catch (RuntimeException e) {
                    log.accept("handler for " + env.receiver + " failed: " + e.getClass().getSimpleName());
                    handled = false;
                }
                if (handled) {
                    log.accept("receiver=" + env.receiver + " type=" + env.type + " seq=" + env.sequence
                            + " body=" + env.body.length() + "B: handled");
                    return Outcome.HANDLED;
                }
            }
        }
        log.accept("receiver=" + env.receiver + " type=" + env.type + " seq=" + env.sequence
                + " body=" + env.body.length() + "B: no handler, dropped");
        return Outcome.DROPPED;
    }
}
