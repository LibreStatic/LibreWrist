package shminterop.shmbridge.phone;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decoder of the {@code health/epochs} frame body
 * {@code {"v":1,"seq":N,"e":[[m,s,h,hn,hl,hh,a,w],...]}}. Pure Java (a tiny JSON reader, so the
 * decoder runs in the host tests without org.json). Strict: anything that does not match the
 * shape throws {@link IllegalArgumentException}.
 */
final class EpochCodec {

    static final int MAX_EPOCHS = 2000;

    static final class Batch {
        final long seq;
        final List<Epoch> epochs;

        Batch(long seq, List<Epoch> epochs) {
            this.seq = seq;
            this.epochs = epochs;
        }
    }

    private EpochCodec() {}

    @SuppressWarnings("unchecked")
    static Batch decode(String json) {
        Object root = new Reader(json).readDocument();
        if (!(root instanceof Map)) throw new IllegalArgumentException("not an object");
        Map<String, Object> o = (Map<String, Object>) root;
        if (!(o.get("v") instanceof Long) || (Long) o.get("v") != 1L) {
            throw new IllegalArgumentException("unsupported version");
        }
        if (!(o.get("seq") instanceof Long)) throw new IllegalArgumentException("missing seq");
        if (!(o.get("e") instanceof List)) throw new IllegalArgumentException("missing e");
        List<Object> rows = (List<Object>) o.get("e");
        if (rows.size() > MAX_EPOCHS) throw new IllegalArgumentException("too many epochs");
        List<Epoch> out = new ArrayList<>(rows.size());
        for (Object r : rows) {
            if (!(r instanceof List) || ((List<Object>) r).size() != 8) {
                throw new IllegalArgumentException("bad epoch row");
            }
            List<Object> row = (List<Object>) r;
            long[] v = new long[8];
            for (int i = 0; i < 8; i++) {
                if (!(row.get(i) instanceof Long)) throw new IllegalArgumentException("non-integer field");
                v[i] = (Long) row.get(i);
            }
            if (v[0] < 0) throw new IllegalArgumentException("bad minute");
            out.add(new Epoch(v[0], (int) v[1], (int) v[2], (int) v[3], (int) v[4], (int) v[5],
                    (int) v[6], (int) v[7]));
        }
        return new Batch((Long) o.get("seq"), out);
    }

    /** Minimal JSON reader: objects, arrays, strings, integers (Long), decimals (Double),
     *  true/false/null. */
    private static final class Reader {
        private final String s;
        private int p;

        Reader(String s) { this.s = s; }

        Object readDocument() {
            Object v = value();
            ws();
            if (p != s.length()) throw err("trailing data");
            return v;
        }

        private IllegalArgumentException err(String m) {
            return new IllegalArgumentException(m + " at " + p);
        }

        private void ws() {
            while (p < s.length() && " \t\r\n".indexOf(s.charAt(p)) >= 0) p++;
        }

        private Object value() {
            ws();
            if (p >= s.length()) throw err("unexpected end");
            char c = s.charAt(p);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (s.startsWith("true", p)) { p += 4; return Boolean.TRUE; }
            if (s.startsWith("false", p)) { p += 5; return Boolean.FALSE; }
            if (s.startsWith("null", p)) { p += 4; return null; }
            return number();
        }

        private Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<>();
            p++;
            ws();
            if (peek('}')) { p++; return m; }
            while (true) {
                ws();
                if (!peek('"')) throw err("key expected");
                String k = string();
                ws();
                if (!peek(':')) throw err("':' expected");
                p++;
                m.put(k, value());
                ws();
                if (peek(',')) { p++; continue; }
                if (peek('}')) { p++; return m; }
                throw err("',' or '}' expected");
            }
        }

        private List<Object> array() {
            List<Object> l = new ArrayList<>();
            p++;
            ws();
            if (peek(']')) { p++; return l; }
            while (true) {
                l.add(value());
                ws();
                if (peek(',')) { p++; continue; }
                if (peek(']')) { p++; return l; }
                throw err("',' or ']' expected");
            }
        }

        private String string() {
            StringBuilder sb = new StringBuilder();
            p++;
            while (p < s.length()) {
                char c = s.charAt(p++);
                if (c == '"') return sb.toString();
                if (c != '\\') { sb.append(c); continue; }
                if (p >= s.length()) break;
                char e = s.charAt(p++);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 't': sb.append('\t'); break;
                    case 'r': sb.append('\r'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'u':
                        if (p + 4 > s.length()) throw err("bad escape");
                        try {
                            sb.append((char) Integer.parseInt(s.substring(p, p + 4), 16));
                        } catch (NumberFormatException ex) {
                            throw err("bad escape");
                        }
                        p += 4;
                        break;
                    default: sb.append(e);
                }
            }
            throw err("unterminated string");
        }

        private Object number() {
            int st = p;
            boolean dec = false;
            while (p < s.length() && "+-0123456789.eE".indexOf(s.charAt(p)) >= 0) {
                char c = s.charAt(p);
                if (c == '.' || c == 'e' || c == 'E') dec = true;
                p++;
            }
            if (st == p) throw err("unexpected character");
            String t = s.substring(st, p);
            try {
                return dec ? (Object) Double.valueOf(t) : (Object) Long.valueOf(t);
            } catch (NumberFormatException e) {
                throw err("bad number");
            }
        }

        private boolean peek(char c) { return p < s.length() && s.charAt(p) == c; }
    }
}
