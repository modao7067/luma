package io.github.modao7067.luma.diag;

import java.util.LinkedHashMap;
import java.util.Map;

public final class DiagRuntimeMetrics {
    private DiagRuntimeMetrics() {}

    public static Map<String, Number> sample() {
        LinkedHashMap<String, Number> out = new LinkedHashMap<>();
        Runtime runtime = Runtime.getRuntime();
        long used = runtime.totalMemory() - runtime.freeMemory();
        long total = runtime.totalMemory();
        long max = runtime.maxMemory();
        out.put("heapUsedBytes", Long.valueOf(Math.max(0L, used)));
        out.put("heapTotalBytes", Long.valueOf(Math.max(0L, total)));
        out.put("heapMaxBytes", Long.valueOf(max > 0L ? max : 0L));
        return out;
    }
}
