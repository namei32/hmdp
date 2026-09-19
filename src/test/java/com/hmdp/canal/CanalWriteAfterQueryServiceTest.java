package com.hmdp.canal;

import com.hmdp.cache.CacheInvalidationPublisher;
import com.hmdp.entity.Shop;
import com.hmdp.entity.Voucher;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.mapper.VoucherMapper;
import com.hmdp.messaging.KafkaTopics;
import com.hmdp.service.MessageOutboxService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CanalWriteAfterQueryServiceTest {

    private CanalWriteAfterQueryService service;

    @Mock
    private ShopMapper shopMapper;
    @Mock
    private VoucherMapper voucherMapper;
    @Mock
    private MessageOutboxService messageOutboxService;
    @Mock
    private CacheInvalidationPublisher cacheInvalidationPublisher;

    @BeforeEach
    void setUp() {
        service = new CanalWriteAfterQueryService(
                shopMapper,
                voucherMapper,
                messageOutboxService,
                cacheInvalidationPublisher, org.mockito.Mockito.mock(com.hmdp.cache.CatalogCacheTasks.class));
    }

    @Test
    void handle_shouldPublishShopChangeAfterQueryingCurrentDatabaseRow() {
        when(shopMapper.selectById(10L)).thenReturn(new Shop().setId(10L).setName("当前店铺名"));

        service.handle(new CanalRowChange(
                "tb_shop",
                "UPDATE",
                10L,
                Map.of("id", "10", "name", "旧店铺名"),
                Map.of("id", "10", "name", "binlog里的新店铺名")));

        ArgumentCaptor<DatabaseChangeNotification> captor =
                ArgumentCaptor.forClass(DatabaseChangeNotification.class);
        verify(messageOutboxService).enqueue(eqTopic(), eqKey("tb_shop:10"), captor.capture());
        DatabaseChangeNotification notification = captor.getValue();
        assertThat(notification.tableName()).isEqualTo("tb_shop");
        assertThat(notification.primaryKey()).isEqualTo(10L);
        assertThat(notification.routedShopId()).isEqualTo(10L);
        assertThat(notification.writeAfterQueryHit()).isTrue();
        verify(cacheInvalidationPublisher).publishShopInvalidation(10L, "canal_binlog_update");
    }

    @Test
    void handle_shouldRouteVoucherInvalidationByDatabaseSnapshotInsteadOfBinlogColumns() {
        when(voucherMapper.selectById(21L)).thenReturn(new Voucher().setId(21L).setShopId(7L));

        service.handle(new CanalRowChange(
                "tb_voucher",
                "UPDATE",
                21L,
                Map.of("id", "21", "shop_id", "99"),
                Map.of("id", "21", "shop_id", "99")));

        ArgumentCaptor<DatabaseChangeNotification> captor =
                ArgumentCaptor.forClass(DatabaseChangeNotification.class);
        verify(messageOutboxService).enqueue(eqTopic(), eqKey("tb_voucher:21"), captor.capture());
        DatabaseChangeNotification notification = captor.getValue();
        assertThat(notification.routedShopId()).isEqualTo(7L);
        assertThat(notification.writeAfterQueryHit()).isTrue();
        verify(cacheInvalidationPublisher).publishVoucherListInvalidation(7L, "canal_binlog_update");
    }

    private static String eqTopic() {
        return org.mockito.ArgumentMatchers.eq(KafkaTopics.DB_CHANGE);
    }

    private static String eqKey(String key) {
        return org.mockito.ArgumentMatchers.eq(key);
    }
}
