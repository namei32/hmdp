package com.hmdp.canal;

import com.alibaba.otter.canal.client.CanalConnector;
import com.alibaba.otter.canal.protocol.CanalEntry;
import com.alibaba.otter.canal.protocol.Message;
import com.hmdp.config.CanalProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Optional Canal client. It reconnects in the background so an unavailable Canal server never prevents the web
 * application from starting.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "hmdp.canal", name = "enabled", havingValue = "true")
public class CanalBinlogListener implements SmartLifecycle {

    private final CanalConnector connector;
    private final CanalProperties properties;
    private final CanalWriteAfterQueryService writeAfterQueryService;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile ExecutorService executor;

    public CanalBinlogListener(
            CanalConnector connector,
            CanalProperties properties,
            CanalWriteAfterQueryService writeAfterQueryService) {
        this.connector = connector;
        this.properties = properties;
        this.writeAfterQueryService = writeAfterQueryService;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "canal-binlog-listener");
            thread.setDaemon(true);
            return thread;
        });
        executor.submit(this::consumeUntilStopped);
    }

    private void consumeUntilStopped() {
        while (running.get()) {
            try {
                connector.connect();
                connector.subscribe(properties.getFilter());
                log.info("Canal listener connected: destination={}, filter={}",
                        properties.getDestination(), properties.getFilter());
                consumeConnected();
            } catch (RuntimeException ex) {
                log.warn("Canal listener connection or consumption failed; retrying", ex);
            } finally {
                disconnectQuietly();
            }
            waitBeforeReconnect();
        }
    }

    private void consumeConnected() {
        while (running.get()) {
            Message message = connector.getWithoutAck(properties.getBatchSize());
            if (message.getId() == -1L || message.getEntries().isEmpty()) {
                waitBeforeReconnect();
                continue;
            }
            try {
                process(message);
                connector.ack(message.getId());
            } catch (Exception ex) {
                connector.rollback(message.getId());
                throw new IllegalStateException("failed to process Canal message " + message.getId(), ex);
            }
        }
    }

    private void process(Message message) throws Exception {
        for (CanalEntry.Entry entry : message.getEntries()) {
            if (entry.getEntryType() != CanalEntry.EntryType.ROWDATA) {
                continue;
            }
            CanalEntry.RowChange rowChange = CanalEntry.RowChange.parseFrom(entry.getStoreValue());
            if (rowChange.getIsDdl()) {
                continue;
            }
            for (CanalEntry.RowData rowData : rowChange.getRowDatasList()) {
                Map<String, String> beforeColumns = toColumns(rowData.getBeforeColumnsList());
                Map<String, String> afterColumns = toColumns(rowData.getAfterColumnsList());
                Long primaryKey = primaryKey(afterColumns, beforeColumns);
                if (primaryKey == null) {
                    log.warn("skip Canal row without numeric id: table={}", entry.getHeader().getTableName());
                    continue;
                }
                writeAfterQueryService.handle(new CanalRowChange(
                        entry.getHeader().getTableName(),
                        rowChange.getEventType().name(),
                        primaryKey,
                        beforeColumns,
                        afterColumns
                ));
            }
        }
    }

    private Map<String, String> toColumns(Iterable<CanalEntry.Column> columns) {
        Map<String, String> values = new LinkedHashMap<>();
        for (CanalEntry.Column column : columns) {
            values.put(column.getName(), column.getIsNull() ? null : column.getValue());
        }
        return values;
    }

    private Long primaryKey(Map<String, String> afterColumns, Map<String, String> beforeColumns) {
        String value = afterColumns.containsKey("id") ? afterColumns.get("id") : beforeColumns.get("id");
        try {
            return value == null || value.isBlank() ? null : Long.valueOf(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private void waitBeforeReconnect() {
        try {
            TimeUnit.MILLISECONDS.sleep(properties.getReconnectDelayMillis());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void disconnectQuietly() {
        try {
            connector.disconnect();
        } catch (RuntimeException ex) {
            log.debug("Canal connector disconnect failed", ex);
        }
    }

    @Override
    public void stop() {
        running.set(false);
        disconnectQuietly();
        ExecutorService currentExecutor = executor;
        if (currentExecutor != null) {
            currentExecutor.shutdownNow();
        }
    }

    @Override
    public void stop(Runnable callback) {
        stop();
        callback.run();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }
}
