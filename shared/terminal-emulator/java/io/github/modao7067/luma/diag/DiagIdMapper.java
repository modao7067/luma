package io.github.modao7067.luma.diag;

import java.util.LinkedHashMap;
import java.util.Map;

public final class DiagIdMapper {
    private static final int MAX_ENTRIES_PER_NAMESPACE = 4096;
    private static final int MAX_RAW_KEY_LENGTH = 256;
    private final Map<String, LinkedHashMap<String, String>> tables = new LinkedHashMap<>();
    private final Map<String, Long> counters = new LinkedHashMap<>();

    public synchronized String session(Object raw) {
        return map("session", "s", raw);
    }

    public synchronized String trace(Object raw) {
        return map("trace", "t", raw);
    }

    public synchronized String span(Object raw) {
        return map("span", "w", raw);
    }

    public synchronized String incident(Object raw) {
        return map("incident", "i", raw);
    }

    public synchronized String parent(Object raw) {
        String text = rawText(raw);
        if (text == null) return null;
        if (isOpaque(text)) return text;
        return map("parent", "w", text);
    }

    public synchronized String map(String namespace, String prefix, Object raw) {
        String text = rawText(raw);
        if (text == null) return null;
        if (namespace == null || namespace.isEmpty()) namespace = "misc";
        if (prefix == null || prefix.isEmpty()) prefix = "w";
        LinkedHashMap<String, String> table = tables.get(namespace);
        if (table == null) {
            final int limit = MAX_ENTRIES_PER_NAMESPACE;
            table = new LinkedHashMap<String, String>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > limit;
                }
            };
            tables.put(namespace, table);
        }
        String existing = table.get(text);
        if (existing != null) return existing;
        Long current = counters.get(prefix);
        long next = current == null ? 1L : current.longValue() + 1L;
        counters.put(prefix, Long.valueOf(next));
        String mapped = prefix + next;
        table.put(text, mapped);
        return mapped;
    }

    private static String rawText(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof CharSequence) && !(raw instanceof Number) && !(raw instanceof Character)) return null;
        String text = String.valueOf(raw);
        if (text.isEmpty()) return null;
        if (text.length() > MAX_RAW_KEY_LENGTH) text = text.substring(0, MAX_RAW_KEY_LENGTH);
        return text;
    }

    public static boolean isOpaque(String value) {
        if (value == null || value.length() < 2 || value.length() > 13) return false;
        char prefix = value.charAt(0);
        if (prefix != 's' && prefix != 't' && prefix != 'w' && prefix != 'i') return false;
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }
}
