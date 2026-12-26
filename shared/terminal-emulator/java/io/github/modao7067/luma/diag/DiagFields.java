package io.github.modao7067.luma.diag;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class DiagFields {
    private DiagFields() {}

    public static Map<String, Object> of(Object... keyValues) {
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        if (keyValues == null) return result;
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            Object key = keyValues[i];
            if (key == null) continue;
            result.put(String.valueOf(key), keyValues[i + 1]);
        }
        return result;
    }

    public static List<Object> list(Object... values) {
        if (values == null) return Collections.emptyList();
        return new ArrayList<>(Arrays.asList(values));
    }
}
