package shminterop.shmbridge.phone;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * A Samsung wearable message envelope (path {@code /samsung_health/wearable_message}), as
 * Health+ sends it to the emulated watch (docs/shealth-watch-link.md). Pure Java.
 *
 * <p>Keys: {@code message} (REQUEST or RESPONSE), {@code type}, {@code sender}, {@code receiver},
 * {@code sequence_num}, {@code version}, {@code source_node}, {@code destination_node},
 * {@code device}, {@code body}. The body is plain text; if the message compression was negotiated
 * on it may be gzip then Base64 (we advertise it off, but both are accepted).</p>
 */
final class WatchEnvelope {

    static final double VERSION = 5.03;

    final String message;
    final String type;
    final String sender;
    final String receiver;
    final long sequence;
    final String sourceNode;
    final String destinationNode;
    /** The {@code device} key (the device type as a decimal string); empty when absent. */
    final String device;
    /** Decoded body text (never null). */
    final String body;

    WatchEnvelope(String message, String type, String sender, String receiver, long sequence,
                  String sourceNode, String destinationNode, String body) {
        this(message, type, sender, receiver, sequence, sourceNode, destinationNode, "", body);
    }

    WatchEnvelope(String message, String type, String sender, String receiver, long sequence,
                  String sourceNode, String destinationNode, String device, String body) {
        this.message = nz(message);
        this.type = nz(type);
        this.sender = nz(sender);
        this.receiver = nz(receiver);
        this.sequence = sequence;
        this.sourceNode = nz(sourceNode);
        this.destinationNode = nz(destinationNode);
        this.device = nz(device);
        this.body = nz(body);
    }

    private static String nz(String s) { return s == null ? "" : s; }

    /**
     * Parses an envelope; null when the text is not a JSON object.
     *
     * @param seqFallback sequence number to use when the envelope has no {@code sequence_num}
     *                    (the {@code seq} extra of the broadcast)
     */
    static WatchEnvelope parse(String json, long seqFallback) {
        Map<String, Object> o = WatchJson.parseObject(json);
        if (o == null) return null;
        Object seq = o.get("sequence_num");
        long sequence = seq instanceof Number ? ((Number) seq).longValue() : seqFallback;
        Object b = o.get("body");
        String body;
        if (b == null) body = "";
        else if (b instanceof String) body = decodeBody((String) b);
        else body = WatchJson.write(b);  // a nested JSON value instead of a string
        return new WatchEnvelope(str(o.get("message")), str(o.get("type")), str(o.get("sender")),
                str(o.get("receiver")), sequence, str(o.get("source_node")),
                str(o.get("destination_node")), str(o.get("device")), body);
    }

    private static String str(Object o) { return o instanceof String ? (String) o : ""; }

    /**
     * Plain text stays as it is. A body that does not look like JSON and decodes as Base64 + gzip
     * is inflated; anything else is returned unchanged.
     */
    static String decodeBody(String body) {
        String t = body.trim();
        if (t.isEmpty() || t.charAt(0) == '{' || t.charAt(0) == '[' || t.charAt(0) == '"') return body;
        try {
            byte[] gz = java.util.Base64.getMimeDecoder().decode(t);
            if (gz.length < 2 || (gz[0] & 0xff) != 0x1f || (gz[1] & 0xff) != 0x8b) return body;
            try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > 0x9c4000) return body;  // same cap Health+ applies
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            return body;
        }
    }

    /**
     * A watch-initiated REQUEST (the watch sends, Health+ answers with a RESPONSE carrying the
     * same {@code sequence_num}).
     *
     * @param device          device type as a decimal string (the receiving side looks it up)
     * @param sourceNode      our {@code device_id}
     * @param destinationNode Health+ package name (or empty)
     */
    static String request(String type, String sender, String receiver, String device, long sequence,
                          String body, String sourceNode, String destinationNode) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("message", "REQUEST");
        m.put("type", type);
        m.put("sender", nz(sender));
        m.put("receiver", nz(receiver));
        m.put("device", nz(device));
        m.put("sequence_num", sequence);
        m.put("version", VERSION);
        m.put("source_node", nz(sourceNode));
        m.put("destination_node", nz(destinationNode));
        m.put("body", nz(body));
        return WatchJson.write(m);
    }

    /**
     * RESPONSE to {@code request}: same {@code sequence_num} and {@code type} (unless
     * {@code type} is given), sender and receiver swapped.
     *
     * @param sourceNode      our {@code device_id}
     * @param destinationNode Health+ package name (or empty)
     */
    static String response(WatchEnvelope request, String type, String body,
                           String sourceNode, String destinationNode) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("message", "RESPONSE");
        m.put("type", type == null || type.isEmpty() ? request.type : type);
        m.put("sender", request.receiver);
        m.put("receiver", request.sender);
        m.put("sequence_num", request.sequence);
        m.put("version", VERSION);
        m.put("source_node", nz(sourceNode));
        m.put("destination_node", nz(destinationNode));
        m.put("body", nz(body));
        return WatchJson.write(m);
    }
}
