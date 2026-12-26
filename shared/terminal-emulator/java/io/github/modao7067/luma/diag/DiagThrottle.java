package io.github.modao7067.luma.diag;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

public final class DiagThrottle {
    private static final int MAX_KEYS = 1024;
    private final LongSupplier monoMs;
    private final LinkedHashMap<String, Long> lastByKey;

    public DiagThrottle(LongSupplier monoMs) {
        this.monoMs = monoMs;
        this.lastByKey = new LinkedHashMap<String, Long>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                return size() > MAX_KEYS;
            }
        };
    }

    public synchronized boolean allow(String key, long windowMs) {
        if (key == null || key.isEmpty() || windowMs <= 0L) return true;
        long now = monoMs.getAsLong();
        Long last = lastByKey.get(key);
        if (last != null && now - last.longValue() < windowMs) return false;
        lastByKey.put(key, Long.valueOf(now));
        return true;
    }

    public synchronized void reset() {
        lastByKey.clear();
    }
}
