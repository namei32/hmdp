package com.hmdp.canal;

import com.hmdp.cache.CacheInvalidationPublisher;
import com.hmdp.cache.CatalogCacheTasks;
import org.springframework.transaction.annotation.Transactional;
import com.hmdp.entity.Shop;
import com.hmdp.entity.Voucher;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.mapper.VoucherMapper;
import com.hmdp.messaging.KafkaTopics;
import com.hmdp.service.MessageOutboxService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Map;

/**
 * Converts Canal row changes into durable domain notifications.
 *
 * <p>The Binlog payload only identifies the changed row. The service queries the primary database again before
 * routing cache invalidation and publishing the event. This write-after-query step prevents stale Binlog columns
 * from routing a notification to the wrong shop when an extreme producer failure or transaction ordering anomaly
 * occurs.</p>
 */
@Slf4j
@Service
public class CanalWriteAfterQueryService {

    private final ShopMapper shopMapper;
    private final VoucherMapper voucherMapper;
    private final MessageOutboxService messageOutboxService;
    private final CacheInvalidationPublisher cacheInvalidationPublisher;
    private final CatalogCacheTasks cacheTasks;

    public CanalWriteAfterQueryService(
            ShopMapper shopMapper,
            VoucherMapper voucherMapper,
            MessageOutboxService messageOutboxService,
            CacheInvalidationPublisher cacheInvalidationPublisher, CatalogCacheTasks cacheTasks) {
        this.shopMapper = shopMapper;
        this.voucherMapper = voucherMapper;
        this.messageOutboxService = messageOutboxService;
        this.cacheInvalidationPublisher = cacheInvalidationPublisher;
        this.cacheTasks = cacheTasks;
    }

    @Transactional
    public void handle(CanalRowChange change) {
        if (change == null || change.tableName() == null || change.primaryKey() == null) {
            return;
        }

        String tableName = change.tableName().toLowerCase(Locale.ROOT);
        switch (tableName) {
            case "tb_shop" -> handleShopChange(change, tableName);
            case "tb_voucher" -> handleVoucherChange(change, tableName);
            default -> log.debug("ignore unregistered Canal table change: table={}, id={}", tableName, change.primaryKey());
        }
    }

    private void handleShopChange(CanalRowChange change, String tableName) {
        Shop current = shopMapper.selectById(change.primaryKey());
        Long shopId = current == null ? change.primaryKey() : current.getId();
        if (shopId!=null) cacheTasks.request("tb_shop".equals(tableName)?"shop":"voucher_list",shopId);
        publish(change, tableName, shopId, current != null);
        cacheInvalidationPublisher.publishShopInvalidation(shopId, invalidationReason(change));
    }

    private void handleVoucherChange(CanalRowChange change, String tableName) {
        Voucher current = voucherMapper.selectById(change.primaryKey());
        Long shopId = current == null ? shopIdFromBinlog(change) : current.getShopId();
        if (shopId!=null) cacheTasks.request("tb_shop".equals(tableName)?"shop":"voucher_list",shopId);
        publish(change, tableName, shopId, current != null);
        cacheInvalidationPublisher.publishVoucherListInvalidation(shopId, invalidationReason(change));
        Long oldShop=parseLong(change.beforeColumns().get("shop_id"));
        if (oldShop!=null && !oldShop.equals(shopId)) {
            cacheTasks.request("voucher_list",oldShop);
            cacheInvalidationPublisher.publishVoucherListInvalidation(oldShop,invalidationReason(change));
        }
    }

    private void publish(CanalRowChange change, String tableName, Long shopId, boolean writeAfterQueryHit) {
        DatabaseChangeNotification notification = new DatabaseChangeNotification(
                tableName,
                normalizeEventType(change.eventType()),
                change.primaryKey(),
                shopId,
                writeAfterQueryHit,
                change.beforeColumns(),
                change.afterColumns(),
                System.currentTimeMillis()
        );
        messageOutboxService.enqueue(KafkaTopics.DB_CHANGE, tableName + ":" + change.primaryKey(), notification);
    }

    private Long shopIdFromBinlog(CanalRowChange change) {
        Long afterShopId = parseLong(change.afterColumns().get("shop_id"));
        return afterShopId != null ? afterShopId : parseLong(change.beforeColumns().get("shop_id"));
    }

    private String invalidationReason(CanalRowChange change) {
        return "canal_binlog_" + normalizeEventType(change.eventType()).toLowerCase(Locale.ROOT);
    }

    private String normalizeEventType(String eventType) {
        return eventType == null || eventType.isBlank() ? "UNKNOWN" : eventType.toUpperCase(Locale.ROOT);
    }

    private Long parseLong(String value) {
        try {
            return value == null || value.isBlank() ? null : Long.valueOf(value);
        } catch (NumberFormatException ex) {
            log.warn("invalid shop_id in Canal payload: {}", value);
            return null;
        }
    }
}
