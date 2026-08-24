package com.hmdp.canal;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** A normalized, single-row database change parsed from a Canal Binlog batch. */
public record CanalRowChange(
        String tableName,
        String eventType,
        Long primaryKey,
        Map<String, String> beforeColumns,
        Map<String, String> afterColumns
) {
    public CanalRowChange {
        beforeColumns = immutableCopy(beforeColumns);
        afterColumns = immutableCopy(afterColumns);
    }

    private static Map<String, String> immutableCopy(Map<String, String> source) {
        return source == null || source.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
