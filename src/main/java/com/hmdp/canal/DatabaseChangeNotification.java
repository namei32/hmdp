package com.hmdp.canal;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Database-change event published through the transactional outbox after a write-after-query snapshot.
 *
 * <p>This is a JavaBean rather than a record because the project's Hutool version serializes records as an empty
 * object. Record-style accessor methods are retained to keep the domain API concise.</p>
 */
@Data
@NoArgsConstructor
public class DatabaseChangeNotification {
    private String tableName;
    private String eventType;
    private Long primaryKey;
    private Long routedShopId;
    private boolean writeAfterQueryHit;
    private Map<String, String> beforeColumns;
    private Map<String, String> afterColumns;
    private long occurredAt;

    public DatabaseChangeNotification(
            String tableName,
            String eventType,
            Long primaryKey,
            Long routedShopId,
            boolean writeAfterQueryHit,
            Map<String, String> beforeColumns,
            Map<String, String> afterColumns,
            long occurredAt) {
        this.tableName = tableName;
        this.eventType = eventType;
        this.primaryKey = primaryKey;
        this.routedShopId = routedShopId;
        this.writeAfterQueryHit = writeAfterQueryHit;
        this.beforeColumns = immutableCopy(beforeColumns);
        this.afterColumns = immutableCopy(afterColumns);
        this.occurredAt = occurredAt;
    }

    public String tableName() {
        return tableName;
    }

    public String eventType() {
        return eventType;
    }

    public Long primaryKey() {
        return primaryKey;
    }

    public Long routedShopId() {
        return routedShopId;
    }

    public boolean writeAfterQueryHit() {
        return writeAfterQueryHit;
    }

    public Map<String, String> beforeColumns() {
        return beforeColumns;
    }

    public Map<String, String> afterColumns() {
        return afterColumns;
    }

    public long occurredAt() {
        return occurredAt;
    }

    private static Map<String, String> immutableCopy(Map<String, String> source) {
        return source == null || source.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
