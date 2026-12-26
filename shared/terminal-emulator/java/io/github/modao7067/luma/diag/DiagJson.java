package io.github.modao7067.luma.diag;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class DiagJson {
    private DiagJson() {}

    public static String stringify(Object value) {
        StringBuilder out = new StringBuilder(128);
        append(out, value);
        return out.toString();
    }

    public static void append(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean) {
            out.append(((Boolean) value).booleanValue() ? "true" : "false");
        } else if (value instanceof Number) {
            Number number = (Number) value;
            if (number instanceof Double || number instanceof Float) {
                double d = number.doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) out.append("null");
                else if (d == Math.rint(d) && Math.abs(d) < 9.0e15) out.append((long) d);
                else out.append(Double.toString(d));
            } else {
                out.append(number.longValue());
            }
        } else if (value instanceof CharSequence || value instanceof Character || value instanceof Enum<?>) {
            quote(out, String.valueOf(value));
        } else if (value instanceof Map<?, ?>) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                if (entry.getKey() == null) continue;
                if (!first) out.append(',');
                first = false;
                quote(out, String.valueOf(entry.getKey()));
                out.append(':');
                append(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof Iterable<?>) {
            out.append('[');
            boolean first = true;
            for (Object item : (Iterable<?>) value) {
                if (!first) out.append(',');
                first = false;
                append(out, item);
            }
            out.append(']');
        } else if (value.getClass().isArray()) {
            out.append('[');
            int length = Array.getLength(value);
            for (int i = 0; i < length; i++) {
                if (i > 0) out.append(',');
                append(out, Array.get(value, i));
            }
            out.append(']');
        } else {
            quote(out, String.valueOf(value));
        }
    }

    public static void quote(StringBuilder out, String text) {
        out.append('"');
        if (text != null) {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"': out.append("\\\""); break;
                    case '\\': out.append("\\\\"); break;
                    case '\b': out.append("\\b"); break;
                    case '\f': out.append("\\f"); break;
                    case '\n': out.append("\\n"); break;
                    case '\r': out.append("\\r"); break;
                    case '\t': out.append("\\t"); break;
                    default:
                        if (c < 0x20 || c == 0x7f) {
                            out.append("\\u");
                            String hex = Integer.toHexString(c);
                            for (int pad = hex.length(); pad < 4; pad++) out.append('0');
                            out.append(hex);
                        } else {
                            out.append(c);
                        }
                }
            }
        }
        out.append('"');
    }

    public static Object parse(String text) {
        if (text == null) return null;
        Parser parser = new Parser(text);
        Object value = parser.value();
        parser.skipWhitespace();
        if (!parser.done()) throw new IllegalArgumentException("Trailing JSON data");
        return value;
    }

    private static final class Parser {
        private final String text;
        private int pos;

        Parser(String text) {
            this.text = text;
        }

        boolean done() {
            return pos >= text.length();
        }

        void skipWhitespace() {
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }

        Object value() {
            skipWhitespace();
            if (pos >= text.length()) throw new IllegalArgumentException("Unexpected end of JSON");
            char c = text.charAt(pos);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (c == 't') { expect("true"); return Boolean.TRUE; }
            if (c == 'f') { expect("false"); return Boolean.FALSE; }
            if (c == 'n') { expect("null"); return null; }
            if (c == '-' || (c >= '0' && c <= '9')) return number();
            throw new IllegalArgumentException("Invalid JSON value");
        }

        private void expect(String token) {
            if (!text.startsWith(token, pos)) throw new IllegalArgumentException("Invalid JSON token");
            pos += token.length();
        }

        private Map<String, Object> object() {
            LinkedHashMap<String, Object> map = new LinkedHashMap<>();
            pos++;
            skipWhitespace();
            if (pos < text.length() && text.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (pos >= text.length() || text.charAt(pos) != '"') throw new IllegalArgumentException("Invalid JSON key");
                String key = string();
                skipWhitespace();
                if (pos >= text.length() || text.charAt(pos) != ':') throw new IllegalArgumentException("Missing JSON colon");
                pos++;
                map.put(key, value());
                skipWhitespace();
                if (pos >= text.length()) throw new IllegalArgumentException("Unterminated JSON object");
                char c = text.charAt(pos++);
                if (c == '}') return map;
                if (c != ',') throw new IllegalArgumentException("Invalid JSON object separator");
            }
        }

        private List<Object> array() {
            ArrayList<Object> list = new ArrayList<>();
            pos++;
            skipWhitespace();
            if (pos < text.length() && text.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(value());
                skipWhitespace();
                if (pos >= text.length()) throw new IllegalArgumentException("Unterminated JSON array");
                char c = text.charAt(pos++);
                if (c == ']') return list;
                if (c != ',') throw new IllegalArgumentException("Invalid JSON array separator");
            }
        }

        private String string() {
            pos++;
            StringBuilder out = new StringBuilder();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') return out.toString();
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                if (pos >= text.length()) throw new IllegalArgumentException("Unterminated JSON escape");
                char escaped = text.charAt(pos++);
                switch (escaped) {
                    case '"': out.append('"'); break;
                    case '\\': out.append('\\'); break;
                    case '/': out.append('/'); break;
                    case 'b': out.append('\b'); break;
                    case 'f': out.append('\f'); break;
                    case 'n': out.append('\n'); break;
                    case 'r': out.append('\r'); break;
                    case 't': out.append('\t'); break;
                    case 'u':
                        if (pos + 4 > text.length()) throw new IllegalArgumentException("Invalid JSON unicode escape");
                        out.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                        pos += 4;
                        break;
                    default:
                        throw new IllegalArgumentException("Invalid JSON escape");
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private Number number() {
            int start = pos;
            boolean decimal = false;
            if (text.charAt(pos) == '-') pos++;
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    decimal = true;
                    pos++;
                } else {
                    break;
                }
            }
            String raw = text.substring(start, pos);
            try {
                if (decimal) return Double.valueOf(raw);
                return Long.valueOf(raw);
            } catch (NumberFormatException failure) {
                throw new IllegalArgumentException("Invalid JSON number");
            }
        }
    }
}
