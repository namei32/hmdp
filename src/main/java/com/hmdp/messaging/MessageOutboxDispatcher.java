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
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CompletableFuture;

@Slf4j
@Component
public class MessageOutboxDispatcher {
    private static final int DEFAULT_BATCH_SIZE = 100;

    private final MessageOutboxService messageOutboxService;
    private final SeckillOrderConsistencyService seckillOrderConsistencyService;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final HmdpMetrics hmdpMetrics;
    private final SchedulerProperties schedulerProperties;

    public MessageOutboxDispatcher(
            MessageOutboxService messageOutboxService,
            SeckillOrderConsistencyService seckillOrderConsistencyService,
            KafkaTemplate<String, Object> kafkaTemplate,
            HmdpMetrics hmdpMetrics,
            SchedulerProperties schedulerProperties) {
        this.messageOutboxService = messageOutboxService;
        this.seckillOrderConsistencyService = seckillOrderConsistencyService;
        this.kafkaTemplate = kafkaTemplate;
        this.hmdpMetrics = hmdpMetrics;
        this.schedulerProperties = schedulerProperties;
    }

    @Scheduled(fixedDelayString = "${hmdp.outbox.publish-fixed-delay:5000}")
    public void publishDueMessagesByLocalScheduler() {
        if (!schedulerProperties.isLocalEnabled()) {
            log.debug("skip local outbox scheduler because hmdp.scheduler.local-enabled=false");
            return;
        }
        publishDueMessages();
    }

    @XxlJob("messageOutboxPublishJob")
    public void publishDueMessagesByXxlJob() {
        publishDueMessages();
    }

    public void publishDueMessages() {
        List<MessageOutbox> messages = messageOutboxService.claimDueMessages(DEFAULT_BATCH_SIZE);
        for (MessageOutbox message : messages) {
            publish(message);
        }
    }

    private void publish(MessageOutbox message) {
        Object payload;
        try {
            payload = deserializePayload(message.getTopic(), message.getPayload());
        } catch (RuntimeException e) {
            log.error("outbox message deserialize failed, id={}, topic={}", message.getId(), message.getTopic(), e);
            hmdpMetrics.recordOutboxDeserializeFailed(message.getTopic());
            messageOutboxService.markDead(message);
            return;
        }

        CompletableFuture<?> future;
        try {
            future = kafkaTemplate.send(message.getTopic(), message.getMessageKey(), payload);
        } catch (RuntimeException ex) {
            // Metadata lookup/serialization can fail before send returns a future.
            // Register the retry and continue with the rest of the claimed batch.
            handleSendFailure(message, ex);
            return;
        }
        future.whenComplete((result, ex) -> {
            if (ex == null) {
                if (!messageOutboxService.markSent(message)) {
                    log.warn("ignore stale outbox success callback, id={}, topic={}, key={}",
                            message.getId(), message.getTopic(), message.getMessageKey());
                    return;
                }
                markBusinessMessageSent(payload);
                hmdpMetrics.recordOutboxSent(message.getTopic());
                log.info("outbox message sent, id={}, topic={}, key={}",
                        message.getId(), message.getTopic(), message.getMessageKey());
                return;
            }
            handleSendFailure(message, ex);
        });
    }

    private void handleSendFailure(MessageOutbox message, Throwable failure) {
        log.error("outbox message send failed, id={}, topic={}, key={}",
                message.getId(), message.getTopic(), message.getMessageKey(), failure);
        hmdpMetrics.recordOutboxFailed(message.getTopic());
        if (!messageOutboxService.markFailed(message)) {
            log.warn("ignore stale outbox failure callback, id={}, topic={}, key={}",
                    message.getId(), message.getTopic(), message.getMessageKey());
        } else if (MessageOutboxStatus.DEAD.equals(message.getStatus())) {
            log.error("outbox message exhausted retries and is now DEAD, id={}, topic={}, key={}",
                    message.getId(), message.getTopic(), message.getMessageKey());
        }
    }

    private Object deserializePayload(String topic, String payload) {
        return switch (topic) {
            case KafkaTopics.BLOG_PUBLISHED -> JSONUtil.toBean(payload, BlogPublishedEvent.class);
            case KafkaTopics.SECKILL_ORDER -> JSONUtil.toBean(payload, VoucherOrder.class);
            case KafkaTopics.DB_CHANGE -> JSONUtil.toBean(payload, DatabaseChangeNotification.class);
            default -> throw new IllegalArgumentException("unsupported outbox topic: " + topic);
        };
    }

    private void markBusinessMessageSent(Object payload) {
        try {
            if (payload instanceof VoucherOrder voucherOrder) {
                seckillOrderConsistencyService.markSent(voucherOrder.getId());
            }
        } catch (RuntimeException e) {
            log.error("mark business message sent failed, payload={}", payload, e);
        }
    }
}
