package shminterop.shmbridge.phone;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The Running coach (periodization training) of Health+ toward the emulated watch
 * (docs/shealth-watch-link.md). Health+ sends its requests from
 * {@code com.samsung.mobile.app.shealth.sport} to {@link #RECEIVER}; the body is a JSON object
 * with {@code command} and {@code message_type}.
 *
 * <ul>
 *   <li>{@code message_type=skip_level_test}, {@code command=update}: Health+ waits for a RESPONSE
 *       whose body is {@code {coachId, message:"skip_level_test", result:"success"}}; with it the
 *       level test is skipped.</li>
 *   <li>{@code message_type=remote_control}, {@code command=start}: fire-and-forget (Health+ passes
 *       no callback). Consumed with no reply; this bridge has nothing that runs the workout, so
 *       the session does not start on the watch.</li>
 * </ul>
 *
 * <p>Anything else is declined, so it falls through to the default drop. Logs carry the command,
 * message type and sequence number only, never values. Pure Java.</p>
 */
final class RunningCoachHandler implements WatchMessageHandler {

    /** The watch app's name as Health+ addresses it (not rewritten by the package rename). */
    static final String RECEIVER = "com.samsung.tizengear.app.shealth.sport";

    /** Told when a level test was skipped (answered), so a result row can follow. */
    interface SkipListener {
        void onSkip(String coachId, long level);
    }

    private final Consumer<String> log;
    private final SkipListener skipListener;

    RunningCoachHandler(Consumer<String> log) { this(log, null); }

    RunningCoachHandler(Consumer<String> log, SkipListener skipListener) {
        this.log = log;
        this.skipListener = skipListener;
    }

    @Override public boolean handle(WatchEnvelope request, WatchReplier replier) {
        Map<String, Object> o = WatchJson.parseObject(request.body);
        if (o == null) return false;
        String command = str(o.get("command"));
        String messageType = str(o.get("message_type"));
        // Health+ serialises the message type with Gson's default enum naming (SKIP_LEVEL_TEST,
        // REMOTE_CONTROL), while the reply it checks uses the lower-case value.
        if ("update".equals(command) && "skip_level_test".equalsIgnoreCase(messageType)) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("coachId", o.get("coachId") instanceof String ? o.get("coachId") : "");
            r.put("message", "skip_level_test");
            r.put("result", "success");
            log.accept("running coach: skip_level_test seq=" + request.sequence + ": answered");
            if (skipListener != null) {
                Object level = o.get("level");
                skipListener.onSkip(str(o.get("coachId")), level instanceof Number ? ((Number) level).longValue() : 0L);
            }
            return replier.reply(WatchJson.write(r));
        }
        if ("start".equals(command) && "remote_control".equalsIgnoreCase(messageType)) {
            log.accept("running coach: start seq=" + request.sequence + ": no workout runner, no reply");
            return true;
        }
        log.accept("running coach: command=" + command + " type=" + messageType + " seq="
                + request.sequence + ": not handled");
        return false;
    }

    private static String str(Object o) { return o instanceof String ? (String) o : ""; }
}
