package com.hmdp.messaging;

import cn.hutool.json.JSONUtil;
import com.hmdp.canal.DatabaseChangeNotification;
import com.hmdp.entity.MessageOutbox;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.event.BlogPublishedEvent;
import com.hmdp.config.SchedulerProperties;
import com.hmdp.monitoring.HmdpMetrics;
import com.hmdp.service.MessageOutboxService;
import com.hmdp.service.SeckillOrderConsistencyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MessageOutboxDispatcherTest {

    private MessageOutboxDispatcher dispatcher;

    @Mock
    private MessageOutboxService messageOutboxService;
    @Mock
    private SeckillOrderConsistencyService seckillOrderConsistencyService;
    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;
    @Mock
    private HmdpMetrics hmdpMetrics;
    private SchedulerProperties schedulerProperties;

    @BeforeEach
    void setUp() {
        schedulerProperties = new SchedulerProperties();
        dispatcher = new MessageOutboxDispatcher(
                messageOutboxService,
                seckillOrderConsistencyService,
                kafkaTemplate,
                hmdpMetrics,
                schedulerProperties);
    }

    @Test
    void publishDueMessages_shouldSendSeckillOrderAndMarkSent() {
        VoucherOrder voucherOrder = new VoucherOrder();
        voucherOrder.setId(10L);
        voucherOrder.setUserId(20L);
        voucherOrder.setVoucherId(30L);

        MessageOutbox message = new MessageOutbox()
                .setId(1L)
                .setTopic(KafkaTopics.SECKILL_ORDER)
                .setMessageKey("10")
                .setPayload(JSONUtil.toJsonStr(voucherOrder));

        CompletableFuture<SendResult<String, Object>> sendFuture = new CompletableFuture<>();
        sendFuture.complete(null);
        when(messageOutboxService.claimDueMessages(100)).thenReturn(List.of(message));
        when(messageOutboxService.markSent(message)).thenReturn(true);
        when(kafkaTemplate.send(eq(KafkaTopics.SECKILL_ORDER), eq("10"), any(Object.class)))
                .thenReturn(sendFuture);

        dispatcher.publishDueMessages();

        verify(messageOutboxService).markSent(message);
        verify(seckillOrderConsistencyService).markSent(10L);
        verify(hmdpMetrics).recordOutboxSent(KafkaTopics.SECKILL_ORDER);
    }

    @Test
    void publishDueMessages_shouldMarkFailedWhenSendFails() {
        MessageOutbox message = new MessageOutbox()
                .setId(1L)
                .setTopic(KafkaTopics.BLOG_PUBLISHED)
                .setMessageKey("2")
                .setPayload("{\"blogId\":1,\"authorId\":2,\"publishedAt\":3}");

        CompletableFuture<SendResult<String, Object>> sendFuture = new CompletableFuture<>();
        sendFuture.completeExceptionally(new RuntimeException("kafka unavailable"));
        when(messageOutboxService.claimDueMessages(100)).thenReturn(List.of(message));
        when(messageOutboxService.markFailed(message)).thenReturn(true);
        when(kafkaTemplate.send(eq(KafkaTopics.BLOG_PUBLISHED), eq("2"), any(BlogPublishedEvent.class)))
                .thenReturn(sendFuture);

        dispatcher.publishDueMessages();

        verify(messageOutboxService).markFailed(message);
        verify(hmdpMetrics).recordOutboxFailed(KafkaTopics.BLOG_PUBLISHED);
    }

    @Test
    void publishDueMessages_shouldRetrySynchronousSendFailureAndContinueClaimedBatch() {
        MessageOutbox first = new MessageOutbox()
                .setId(4L).setTopic(KafkaTopics.BLOG_PUBLISHED).setMessageKey("4")
                .setPayload("{\"blogId\":4,\"authorId\":2,\"publishedAt\":3}");
        MessageOutbox second = new MessageOutbox()
                .setId(5L).setTopic(KafkaTopics.BLOG_PUBLISHED).setMessageKey("5")
                .setPayload("{\"blogId\":5,\"authorId\":2,\"publishedAt\":3}");
        when(messageOutboxService.claimDueMessages(100)).thenReturn(List.of(first, second));
        when(kafkaTemplate.send(eq(KafkaTopics.BLOG_PUBLISHED), eq("4"), any(BlogPublishedEvent.class)))
                .thenThrow(new org.springframework.kafka.KafkaException("metadata unavailable"));
        when(messageOutboxService.markFailed(first)).thenReturn(true);
        when(kafkaTemplate.send(eq(KafkaTopics.BLOG_PUBLISHED), eq("5"), any(BlogPublishedEvent.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(messageOutboxService.markSent(second)).thenReturn(true);

        assertDoesNotThrow(() -> dispatcher.publishDueMessages());

        verify(messageOutboxService).markFailed(first);
        verify(messageOutboxService, never()).markSent(first);
        verify(messageOutboxService).markSent(second);
        verify(hmdpMetrics).recordOutboxFailed(KafkaTopics.BLOG_PUBLISHED);
        verify(hmdpMetrics).recordOutboxSent(KafkaTopics.BLOG_PUBLISHED);
    }

    @Test
    void publishDueMessages_shouldDeserializeAndSendDatabaseChangeNotification() {
        DatabaseChangeNotification notification = new DatabaseChangeNotification(
                "tb_voucher",
                "UPDATE",
                12L,
                3L,
                true,
                Map.of("id", "12"),
                Map.of("id", "12", "shop_id", "3"),
                123L
        );
        MessageOutbox message = new MessageOutbox()
                .setId(2L)
                .setTopic(KafkaTopics.DB_CHANGE)
                .setMessageKey("tb_voucher:12")
                .setPayload(JSONUtil.toJsonStr(notification));

        CompletableFuture<SendResult<String, Object>> sendFuture = new CompletableFuture<>();
        sendFuture.complete(null);
        when(messageOutboxService.claimDueMessages(100)).thenReturn(List.of(message));
        when(messageOutboxService.markSent(message)).thenReturn(true);
        when(kafkaTemplate.send(eq(KafkaTopics.DB_CHANGE), eq("tb_voucher:12"), any(DatabaseChangeNotification.class)))
                .thenReturn(sendFuture);

        dispatcher.publishDueMessages();

        verify(messageOutboxService).markSent(message);
        verify(hmdpMetrics).recordOutboxSent(KafkaTopics.DB_CHANGE);
    }

    @Test
    void publishDueMessages_shouldMarkPermanentPayloadFailureDead() {
        MessageOutbox message = new MessageOutbox()
                .setId(3L)
                .setTopic("unsupported.topic")
                .setMessageKey("3")
                .setPayload("{}");
        when(messageOutboxService.claimDueMessages(100)).thenReturn(List.of(message));

        dispatcher.publishDueMessages();

        verify(messageOutboxService).markDead(message);
        verify(kafkaTemplate, never()).send(any(), any(), any());
    }

    @Test
    void publishDueMessagesByLocalScheduler_shouldSkipWhenLocalSchedulerDisabled() {
        schedulerProperties.setLocalEnabled(false);

        dispatcher.publishDueMessagesByLocalScheduler();

        verify(messageOutboxService, never()).claimDueMessages(100);
    }
}
