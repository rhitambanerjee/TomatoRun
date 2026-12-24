package com.tomato.util;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** Minimal, dependency-free JSON reader/writer (the build has no external libraries). */
public final class Json {
    private Json() {}

    public static final class JsonException extends RuntimeException {
        public JsonException(String m) { super(m); }
    }

    // ---------------------------------------------------------------- parse
    public static Object parse(String s) {
        Parser p = new Parser(s);
        p.ws();
        Object v = p.value(0);
        p.ws();
        if (p.i != s.length()) throw new JsonException("Unexpected trailing content at position " + p.i);
        return v;
    }

    private static final class Parser {
        final String s;
        int i;
        Parser(String s) { this.s = s; }

        JsonException err(String m) { return new JsonException(m + " at position " + i); }

        void ws() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') i++; else break;
            }
        }

        Object value(int depth) {
            if (depth > 64) throw err("Nesting too deep");
            if (i >= s.length()) throw err("Unexpected end of input");
            char c = s.charAt(i);
            switch (c) {
                case '{': return object(depth);
                case '[': return array(depth);
                case '"': return string();
                case 't': lit("true"); return Boolean.TRUE;
                case 'f': lit("false"); return Boolean.FALSE;
                case 'n': lit("null"); return null;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) return number();
                    throw err("Unexpected character '" + c + "'");
            }
        }

        void lit(String w) {
            if (!s.startsWith(w, i)) throw err("Invalid literal");
            i += w.length();
        }

        Map<String, Object> object(int depth) {
            Map<String, Object> m = new LinkedHashMap<>();
            i++; ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (true) {
                ws();
                if (i >= s.length() || s.charAt(i) != '"') throw err("Expected string key");
                String k = string();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') throw err("Expected ':'");
                i++; ws();
                m.put(k, value(depth + 1));
                ws();
                if (i >= s.length()) throw err("Unterminated object");
                char c = s.charAt(i++);
                if (c == ',') continue;
                if (c == '}') return m;
                throw err("Expected ',' or '}'");
            }
        }

        List<Object> array(int depth) {
            List<Object> l = new ArrayList<>();
            i++; ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return l; }
            while (true) {
                ws();
                l.add(value(depth + 1));
                ws();
                if (i >= s.length()) throw err("Unterminated array");
                char c = s.charAt(i++);
                if (c == ',') continue;
                if (c == ']') return l;
                throw err("Expected ',' or ']'");
            }
        }

        String string() {
            StringBuilder sb = new StringBuilder();
            i++; // opening quote
            while (true) {
                if (i >= s.length()) throw err("Unterminated string");
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c < 0x20) throw err("Control character in string");
                if (c != '\\') { sb.append(c); continue; }
                if (i >= s.length()) throw err("Bad escape");
                char e = s.charAt(i++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 > s.length()) throw err("Bad unicode escape");
                        try { sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); }
                        catch (NumberFormatException ex) { throw err("Bad unicode escape"); }
                        i += 4;
                        break;
                    default: throw err("Bad escape");
                }
            }
        }

        Object number() {
            int st = i;
            if (s.charAt(i) == '-') i++;
            int digits = 0;
            while (i < s.length() && Character.isDigit(s.charAt(i))) { i++; digits++; }
            if (digits == 0) throw err("Invalid number");
            boolean frac = false;
            if (i < s.length() && s.charAt(i) == '.') {
                frac = true; i++;
                int f = 0;
                while (i < s.length() && Character.isDigit(s.charAt(i))) { i++; f++; }
                if (f == 0) throw err("Invalid number");
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                frac = true; i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                int f = 0;
                while (i < s.length() && Character.isDigit(s.charAt(i))) { i++; f++; }
                if (f == 0) throw err("Invalid number");
            }
            String t = s.substring(st, i);
            if (!frac) {
                try { return Long.parseLong(t); } catch (NumberFormatException ignore) { /* fall through */ }
            }
            return Double.parseDouble(t);
        }
    }

    // ------------------------------------------------------------ stringify
    public static String stringify(Object o) {
        StringBuilder sb = new StringBuilder(256);
        write(sb, o, false);
        return sb.toString();
    }

    /** Stable form (sorted keys) used to fingerprint request bodies. */
    public static String canonical(Object o) {
        StringBuilder sb = new StringBuilder(256);
        write(sb, o, true);
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object o, boolean sorted) {
        if (o == null) { sb.append("null"); return; }
        if (o instanceof CharSequence cs) { str(sb, cs.toString()); return; }
        if (o instanceof Boolean b) { sb.append(b ? "true" : "false"); return; }
        if (o instanceof BigDecimal bd) {
            BigDecimal n = bd.stripTrailingZeros();
            sb.append(n.scale() < 0 ? n.setScale(0).toPlainString() : n.toPlainString());
            return;
        }
        if (o instanceof Double || o instanceof Float) {
            double d = ((Number) o).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) sb.append("null");
            else if (d == Math.rint(d) && Math.abs(d) < 1e15) sb.append((long) d);
            else sb.append(d);
            return;
        }
        if (o instanceof Number n) { sb.append(n); return; }
        if (o instanceof Instant t) { str(sb, t.toString()); return; }
        if (o instanceof Enum<?> e) { str(sb, e.name()); return; }
        if (o instanceof Map<?, ?> m) {
            Collection<? extends Map.Entry<?, ?>> entries = m.entrySet();
            if (sorted) {
                List<Map.Entry<?, ?>> l = new ArrayList<>(m.entrySet());
                l.sort(Comparator.comparing(en -> String.valueOf(en.getKey())));
                entries = l;
            }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : entries) {
                if (!first) sb.append(',');
                first = false;
                str(sb, String.valueOf(e.getKey()));
                sb.append(':');
                write(sb, e.getValue(), sorted);
            }
            sb.append('}');
            return;
        }
        if (o instanceof Iterable<?> it) {
            sb.append('[');
            boolean first = true;
            for (Object x : it) {
                if (!first) sb.append(',');
                first = false;
                write(sb, x, sorted);
            }
            sb.append(']');
            return;
        }
        if (o instanceof Object[] arr) { write(sb, Arrays.asList(arr), sorted); return; }
        str(sb, o.toString());
    }

    private static void str(StringBuilder sb, String s) {
        sb.append('"');
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c);
            }
        }
        sb.append('"');
    }

    /** Tiny helper for building ordered maps: Json.map("a", 1, "b", 2). */
    public static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int k = 0; k + 1 < kv.length; k += 2) m.put((String) kv[k], kv[k + 1]);
        return m;
    }
}
