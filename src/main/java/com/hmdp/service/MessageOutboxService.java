package com.hmdp.service;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.entity.MessageOutbox;
import com.hmdp.mapper.MessageOutboxMapper;
import com.hmdp.messaging.MessageOutboxStatus;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

@Service
public class MessageOutboxService extends ServiceImpl<MessageOutboxMapper, MessageOutbox> {
    private static final int MAX_RETRY_DELAY_SECONDS = 300;
    private static final int SENDING_TIMEOUT_SECONDS = 120;
    static final int MAX_RETRY_COUNT = 8;

    public void enqueue(String topic, String messageKey, Object payload) {
        LocalDateTime now = LocalDateTime.now();
        MessageOutbox message = new MessageOutbox()
                .setTopic(topic)
                .setMessageKey(messageKey)
                .setPayload(JSONUtil.toJsonStr(payload))
                .setStatus(MessageOutboxStatus.INIT)
                .setRetryCount(0)
                .setNextRetryTime(now)
                .setCreateTime(now)
                .setUpdateTime(now);
        if (!save(message)) {
            throw new IllegalStateException("outbox save returned false, topic=" + topic + ", key=" + messageKey);
        }
    }

    public List<MessageOutbox> claimDueMessages(int batchSize) {
        LocalDateTime now = nowWithoutNanos();
        List<MessageOutbox> dueMessages = lambdaQuery()
                .and(wrapper -> wrapper
                        .in(MessageOutbox::getStatus, MessageOutboxStatus.INIT, MessageOutboxStatus.FAILED)
                        .le(MessageOutbox::getNextRetryTime, now)
                        .or()
                        .eq(MessageOutbox::getStatus, MessageOutboxStatus.SENDING)
                        .le(MessageOutbox::getNextRetryTime, now))
                .orderByAsc(MessageOutbox::getNextRetryTime)
                .last("LIMIT " + batchSize)
                .list();

        return dueMessages.stream()
                .filter(this::claimMessage)
                .toList();
    }

    public boolean markSent(MessageOutbox message) {
        boolean updated = lambdaUpdate()
                .eq(MessageOutbox::getId, message.getId())
                .eq(MessageOutbox::getStatus, MessageOutboxStatus.SENDING)
                .eq(MessageOutbox::getNextRetryTime, message.getNextRetryTime())
                .set(MessageOutbox::getStatus, MessageOutboxStatus.SENT)
                .set(MessageOutbox::getUpdateTime, nowWithoutNanos())
                .update();
        if (updated) {
            message.setStatus(MessageOutboxStatus.SENT);
        }
        return updated;
    }

    public boolean markFailed(MessageOutbox message) {
        int retryCount = message.getRetryCount() == null ? 1 : message.getRetryCount() + 1;
        String targetStatus = statusAfterFailure(retryCount);
        LocalDateTime nextRetryTime = nowWithoutNanos().plusSeconds(calculateRetryDelaySeconds(retryCount));
        boolean updated = lambdaUpdate()
                .eq(MessageOutbox::getId, message.getId())
                .eq(MessageOutbox::getStatus, MessageOutboxStatus.SENDING)
                .eq(MessageOutbox::getNextRetryTime, message.getNextRetryTime())
                .set(MessageOutbox::getStatus, targetStatus)
                .set(MessageOutbox::getRetryCount, retryCount)
                .set(MessageOutbox::getNextRetryTime, nextRetryTime)
                .set(MessageOutbox::getUpdateTime, nowWithoutNanos())
                .update();
        if (updated) {
            message.setStatus(targetStatus);
            message.setRetryCount(retryCount);
            message.setNextRetryTime(nextRetryTime);
        }
        return updated;
    }

    public boolean markDead(MessageOutbox message) {
        boolean updated = lambdaUpdate()
                .eq(MessageOutbox::getId, message.getId())
                .eq(MessageOutbox::getStatus, MessageOutboxStatus.SENDING)
                .eq(MessageOutbox::getNextRetryTime, message.getNextRetryTime())
                .set(MessageOutbox::getStatus, MessageOutboxStatus.DEAD)
                .set(MessageOutbox::getUpdateTime, nowWithoutNanos())
                .update();
        if (updated) {
            message.setStatus(MessageOutboxStatus.DEAD);
        }
        return updated;
    }

    public MessageOutbox findLatest(String topic, String messageKey) {
        List<MessageOutbox> messages = lambdaQuery()
                .eq(MessageOutbox::getTopic, topic)
                .eq(MessageOutbox::getMessageKey, messageKey)
                .orderByDesc(MessageOutbox::getId)
                .last("LIMIT 1")
                .list();
        return messages.isEmpty() ? null : messages.get(0);
    }

    public List<MessageOutbox> findStaleUnsentMessages(String topic, long staleSeconds, int limit) {
        LocalDateTime cutoff = LocalDateTime.now().minusSeconds(staleSeconds);
        return lambdaQuery()
                .eq(MessageOutbox::getTopic, topic)
                .in(MessageOutbox::getStatus, MessageOutboxStatus.INIT,
                        MessageOutboxStatus.FAILED, MessageOutboxStatus.SENDING)
                .le(MessageOutbox::getUpdateTime, cutoff)
                .orderByAsc(MessageOutbox::getUpdateTime)
                .last("LIMIT " + Math.max(limit, 1))
                .list();
    }

    public boolean requeueNow(MessageOutbox message) {
        if (MessageOutboxStatus.SENT.equals(message.getStatus())
                || MessageOutboxStatus.DEAD.equals(message.getStatus())) {
            return false;
        }
        LocalDateTime now = nowWithoutNanos();
        boolean updated = lambdaUpdate()
                .eq(MessageOutbox::getId, message.getId())
                .eq(MessageOutbox::getStatus, message.getStatus())
                .eq(MessageOutbox::getNextRetryTime, message.getNextRetryTime())
                .set(MessageOutbox::getStatus, MessageOutboxStatus.FAILED)
                .set(MessageOutbox::getNextRetryTime, now)
                .set(MessageOutbox::getUpdateTime, now)
                .update();
        if (updated) {
            message.setStatus(MessageOutboxStatus.FAILED);
            message.setNextRetryTime(now);
        }
        return updated;
    }

    private boolean claimMessage(MessageOutbox message) {
        LocalDateTime now = nowWithoutNanos();
        LocalDateTime sendingDeadline = now.plusSeconds(SENDING_TIMEOUT_SECONDS);
        boolean claimed = lambdaUpdate()
                .eq(MessageOutbox::getId, message.getId())
                .eq(MessageOutbox::getStatus, message.getStatus())
                .eq(MessageOutbox::getNextRetryTime, message.getNextRetryTime())
                .set(MessageOutbox::getStatus, MessageOutboxStatus.SENDING)
                .set(MessageOutbox::getNextRetryTime, sendingDeadline)
                .set(MessageOutbox::getUpdateTime, now)
                .update();
        if (claimed) {
            message.setStatus(MessageOutboxStatus.SENDING);
            message.setNextRetryTime(sendingDeadline);
            message.setUpdateTime(now);
        }
        return claimed;
    }

    private int calculateRetryDelaySeconds(int retryCount) {
        int delay = 1 << Math.min(retryCount, 8);
        return Math.min(delay, MAX_RETRY_DELAY_SECONDS);
    }

    static String statusAfterFailure(int retryCount) {
        return retryCount >= MAX_RETRY_COUNT
                ? MessageOutboxStatus.DEAD
                : MessageOutboxStatus.FAILED;
    }

    private LocalDateTime nowWithoutNanos() {
        return LocalDateTime.now().withNano(0);
    }
}
