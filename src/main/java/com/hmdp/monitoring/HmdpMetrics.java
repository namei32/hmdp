package com.hmdp.monitoring;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

@Component
public class HmdpMetrics {

    private final MeterRegistry registry;

    public HmdpMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public Timer.Sample startAiChat() {
        return Timer.start(registry);
    }

    public void recordAiChatSuccess(Timer.Sample sample) {
        stopAiChat(sample, "success", "none");
    }

    public void recordAiChatError(Timer.Sample sample, Throwable throwable) {
        stopAiChat(sample, "error", throwable == null ? "unknown" : throwable.getClass().getSimpleName());
    }

    public void recordOutboxSent(String topic) {
        recordOutbox(topic, "sent");
    }

    public void recordOutboxFailed(String topic) {
        recordOutbox(topic, "failed");
    }

    public void recordOutboxDeserializeFailed(String topic) {
        recordOutbox(topic, "deserialize_failed");
    }

    public void recordSeckillReconciliation(String action, int count) {
        if (count <= 0) {
            return;
        }
        registry.counter("hmdp.seckill.reconciliation.actions", "action", safe(action))
                .increment(count);
    }

    public void recordShopCacheLookup(String tier) {
        registry.counter("hmdp.cache.lookups", "cache", "shop", "tier", safe(tier))
                .increment();
    }

    private void recordOutbox(String topic, String result) {
        registry.counter("hmdp.outbox.messages", "topic", safe(topic), "result", safe(result))
                .increment();
    }

    private void stopAiChat(Timer.Sample sample, String result, String exception) {
        if (sample == null) {
            return;
        }
        sample.stop(Timer.builder("hmdp.ai.chat.duration")
                .description("Duration of AI customer-service chat handling")
                .tag("result", safe(result))
                .tag("exception", safe(exception))
                .register(registry));
    }

    private String safe(String value) {
        return value == null || value.isBlank() ? "unknown" : value;
    }
}
