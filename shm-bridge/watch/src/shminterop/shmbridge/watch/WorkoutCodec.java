package shminterop.shmbridge.watch;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON form of a {@link WorkoutSession} (format: docs/workouts.md), schema version
 * {@link WorkoutSession#SCHEMA_VERSION}. A small writer and parser of its own instead of org.json, so
 * the same code runs in the host tests (the platform's org.json is not on the host classpath).
 * Values that were not recorded are written as {@code null} and read back as NaN. A finished session
 * also carries a derived {@code summary} object; {@link #decode} ignores it and the reader recomputes.
 */
final class WorkoutCodec {
    private WorkoutCodec() {}

    // ------------------------------------------------------------------ encode

    static String encode(WorkoutSession s) {
        StringBuilder b = new StringBuilder(1024 + 40 * (s.hr.size() + s.loc.size() + s.speed.size()));
        b.append("{\"schema\":").append(WorkoutSession.SCHEMA_VERSION);
        b.append(",\"id\":"); str(b, s.id);
        b.append(",\"sport\":"); str(b, s.sport);
        b.append(",\"status\":"); str(b, s.status);
        b.append(",\"start\":").append(s.startMs);
        b.append(",\"end\":"); num(b, s.endMs == 0 ? Double.NaN : s.endMs);
        b.append(",\"endReason\":"); if (s.endReason == null) b.append("null"); else str(b, s.endReason);
        b.append(",\"updated\":").append(s.updatedMs);
        b.append(",\"gps\":").append(s.gps);
        b.append(",\"flags\":[");
        for (int i = 0; i < s.flags.size(); i++) { if (i > 0) b.append(','); str(b, s.flags.get(i)); }
        b.append("],\"checkpoint\":");
        if (s.checkpointAtMs == 0) b.append("null");
        else b.append('[').append(s.checkpointAtMs).append(',').append(s.checkpointActiveMs).append(']');
        b.append(",\"pauses\":[");
        for (int i = 0; i < s.pauses.size(); i++) {
            long[] p = s.pauses.get(i);
            if (i > 0) b.append(',');
            b.append('[').append(p[0]).append(',');
            if (p[1] == 0) b.append("null"); else b.append(p[1]);
            b.append(']');
        }
        b.append("],\"totals\":{\"distanceM\":"); num(b, s.distanceM);
        b.append(",\"caloriesKcal\":"); num(b, s.caloriesKcal);
        b.append(",\"steps\":"); num(b, s.steps);
        b.append(",\"elevGainM\":"); num(b, s.elevGainM);
        b.append(",\"elevLossM\":"); num(b, s.elevLossM);
        b.append(",\"altMinM\":"); num(b, s.altMin);
        b.append(",\"altMaxM\":"); num(b, s.altMax);
        b.append("},\"hr\":"); series(b, s.hr, 2);
        b.append(",\"loc\":"); series(b, s.loc, 5);
        b.append(",\"speed\":"); series(b, s.speed, 2);
        if (s.status.equals(WorkoutSession.FINISHED)) {
            WorkoutSession.Summary m = s.summary(s.endMs);
            b.append(",\"summary\":{\"start\":").append(m.startMs).append(",\"end\":").append(m.endMs);
            b.append(",\"activeMs\":").append(m.activeMs);
            b.append(",\"distanceM\":"); num(b, m.distanceM);
            b.append(",\"caloriesKcal\":"); num(b, m.caloriesKcal);
            b.append(",\"steps\":"); num(b, m.steps);
            b.append(",\"hrMean\":"); num(b, m.hrMean);
            b.append(",\"hrMax\":"); num(b, m.hrMax);
            b.append(",\"hrMin\":"); num(b, m.hrMin);
            b.append(",\"speedMeanMps\":"); num(b, m.speedMean);
            b.append(",\"speedMaxMps\":"); num(b, m.speedMax);
            b.append(",\"altMinM\":"); num(b, m.altMin);
            b.append(",\"altMaxM\":"); num(b, m.altMax);
            b.append(",\"elevGainM\":"); num(b, m.elevGainM);
            b.append(",\"elevLossM\":"); num(b, m.elevLossM);
            b.append('}');
        }
        return b.append('}').toString();
    }

    private static void series(StringBuilder b, List<double[]> rows, int width) {
        b.append('[');
        for (int i = 0; i < rows.size(); i++) {
            double[] r = rows.get(i);
            if (i > 0) b.append(',');
            b.append('[').append((long) r[0]);
            for (int c = 1; c < width; c++) { b.append(','); num(b, r[c]); }
            b.append(']');
        }
        b.append(']');
    }

    private static void num(StringBuilder b, double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) b.append("null");
        else if (v == Math.rint(v) && Math.abs(v) < 1e15) b.append((long) v);
        else b.append(v);
    }

    private static void str(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        b.append('"');
    }

    // ------------------------------------------------------------------ decode

    /** Throws {@link IllegalArgumentException} for text that is not a session of a known schema. */
    static WorkoutSession decode(String json) {
        Object root = new Parser(json).parseDocument();
        if (!(root instanceof Map)) throw new IllegalArgumentException("not an object");
        Map<?, ?> o = (Map<?, ?>) root;
        long schema = (long) req(o, "schema");
        if (schema < 1 || schema > WorkoutSession.SCHEMA_VERSION) {
            throw new IllegalArgumentException("unsupported schema " + schema);
        }
        WorkoutSession s = new WorkoutSession((String) req(o, "id"), (String) req(o, "sport"),
                (long) req(o, "start"));
        s.status = (String) req(o, "status");
        if (!s.status.equals(WorkoutSession.IN_PROGRESS) && !s.status.equals(WorkoutSession.FINISHED)) {
            throw new IllegalArgumentException("bad status");
        }
        Object end = o.get("end");
        s.endMs = end == null ? 0 : (long) end;
        s.endReason = (String) o.get("endReason");
        Object upd = o.get("updated");
        s.updatedMs = upd == null ? 0 : (long) upd;
        s.gps = Boolean.TRUE.equals(o.get("gps"));
        for (Object f : list(o.get("flags"))) s.flags.add((String) f);
        Object cp = o.get("checkpoint");
        if (cp != null) {
            List<?> c = (List<?>) cp;
            s.checkpointAtMs = (long) c.get(0);
            s.checkpointActiveMs = (long) c.get(1);
        }
        for (Object p : list(o.get("pauses"))) {
            List<?> r = (List<?>) p;
            s.pauses.add(new long[] {(long) r.get(0), r.get(1) == null ? 0 : (long) r.get(1)});
        }
        Map<?, ?> t = o.get("totals") instanceof Map ? (Map<?, ?>) o.get("totals") : new LinkedHashMap<>();
        s.distanceM = dbl(t.get("distanceM"));
        s.caloriesKcal = dbl(t.get("caloriesKcal"));
        s.steps = dbl(t.get("steps"));
        s.elevGainM = dbl(t.get("elevGainM"));
        s.elevLossM = dbl(t.get("elevLossM"));
        s.altMin = dbl(t.get("altMinM"));
        s.altMax = dbl(t.get("altMaxM"));
        readSeries(o.get("hr"), s.hr, 2);
        readSeries(o.get("loc"), s.loc, 5);
        readSeries(o.get("speed"), s.speed, 2);
        return s;
    }

    private static void readSeries(Object v, List<double[]> out, int width) {
        for (Object r : list(v)) {
            List<?> row = (List<?>) r;
            if (row.size() < width) throw new IllegalArgumentException("short row");
            double[] d = new double[width];
            for (int i = 0; i < width; i++) d[i] = dbl(row.get(i));
            out.add(d);
        }
    }

    private static List<?> list(Object v) { return v == null ? new ArrayList<>() : (List<?>) v; }

    private static Object req(Map<?, ?> o, String key) {
        Object v = o.get(key);
        if (v == null) throw new IllegalArgumentException("missing " + key);
        return v;
    }

    private static double dbl(Object v) { return v == null ? Double.NaN : ((Number) v).doubleValue(); }

    /** Recursive-descent JSON parser: objects, arrays, strings, numbers (Long when integral), true, false, null. */
    private static final class Parser {
        private final String s;
        private int i;

        Parser(String s) { this.s = s; }

        Object parseDocument() {
            Object v = value();
            ws();
            if (i != s.length()) throw err("trailing data");
            return v;
        }

        private IllegalArgumentException err(String m) { return new IllegalArgumentException(m + " at " + i); }

        private void ws() { while (i < s.length() && s.charAt(i) <= ' ') i++; }

        private Object value() {
            ws();
            if (i >= s.length()) throw err("unexpected end");
            char c = s.charAt(i);
            switch (c) {
                case '{': return object();
                case '[': return array();
                case '"': return string();
                case 't': return literal("true", Boolean.TRUE);
                case 'f': return literal("false", Boolean.FALSE);
                case 'n': return literal("null", null);
                default: return number();
            }
        }

        private Object literal(String word, Object v) {
            if (!s.startsWith(word, i)) throw err("bad literal");
            i += word.length();
            return v;
        }

        private Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++;
            ws();
            if (peek('}')) { i++; return m; }
            while (true) {
                ws();
                if (!peek('"')) throw err("key expected");
                String k = string();
                ws();
                if (!peek(':')) throw err("':' expected");
                i++;
                m.put(k, value());
                ws();
                if (peek(',')) { i++; continue; }
                if (peek('}')) { i++; return m; }
                throw err("',' or '}' expected");
            }
        }

        private List<Object> array() {
            List<Object> l = new ArrayList<>();
            i++;
            ws();
            if (peek(']')) { i++; return l; }
            while (true) {
                l.add(value());
                ws();
                if (peek(',')) { i++; continue; }
                if (peek(']')) { i++; return l; }
                throw err("',' or ']' expected");
            }
        }

        private boolean peek(char c) { return i < s.length() && s.charAt(i) == c; }

        private String string() {
            StringBuilder b = new StringBuilder();
            i++;
            while (true) {
                if (i >= s.length()) throw err("unterminated string");
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') { b.append(c); continue; }
                if (i >= s.length()) throw err("bad escape");
                char e = s.charAt(i++);
                switch (e) {
                    case 'n': b.append('\n'); break;
                    case 't': b.append('\t'); break;
                    case 'r': b.append('\r'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'u':
                        if (i + 4 > s.length()) throw err("bad escape");
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                        break;
                    default: b.append(e); // \" \\ \/
                }
            }
        }

        private Object number() {
            int st = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (st == i) throw err("unexpected character");
            String t = s.substring(st, i);
            try {
                if (t.indexOf('.') < 0 && t.indexOf('e') < 0 && t.indexOf('E') < 0) return Long.parseLong(t);
                return Double.parseDouble(t);
            } catch (NumberFormatException e) {
                throw err("bad number");
            }
        }
    }
}
