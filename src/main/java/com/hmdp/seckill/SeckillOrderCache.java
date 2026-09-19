package com.hmdp.seckill;

import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

@Component
@RequiredArgsConstructor
public class SeckillOrderCache {
    private final StringRedisTemplate redis;
    private final SeckillOrderProperties properties;
    private static final DefaultRedisScript<List> GATE = script("gate", List.class);
    private static final DefaultRedisScript<Long> SNAPSHOT = script("snapshot", Long.class);

    public enum Status { ALLOW, MISS, PURCHASED, SOLD_OUT, NOT_STARTED, ENDED, BUSY }
    public record Decision(Status status, Long orderId) {}

    public static String root(long voucherId) { return "seckill:confirmed:{" + voucherId + "}:"; }
    public static String metadataKey(long voucherId) { return root(voucherId) + "metadata"; }
    public static String buyerKey(long voucherId, long userId) { return root(voucherId) + "buyer:" + userId; }

    public Decision inspect(long voucherId, long userId, boolean chargeAdmission) {
        List<?> values = redis.execute(GATE,
                List.of(metadataKey(voucherId), buyerKey(voucherId, userId), root(voucherId) + "rate"),
                chargeAdmission ? "1" : "0", String.valueOf(Math.max(1, properties.getAdmissionBurst())),
                String.valueOf(Math.max(1, properties.getAdmissionRate())));
        if (values == null || values.size() != 2) throw new IllegalStateException("unknown admission result");
        String id = String.valueOf(values.get(1));
        return new Decision(Status.valueOf(String.valueOf(values.get(0))), id.isEmpty() ? null : Long.valueOf(id));
    }

    public void warm(SeckillOrderRepository.Inventory inventory) {
        Long result = redis.execute(SNAPSHOT, List.of(metadataKey(inventory.voucherId())),
                String.valueOf(inventory.version()), String.valueOf(inventory.stock()),
                String.valueOf(inventory.beginMillis()), String.valueOf(inventory.endMillis()),
                String.valueOf(Math.max(1, properties.getMetadataTtlSeconds())));
        if (result == null) throw new IllegalStateException("unknown metadata update result");
    }

    public void remember(SeckillOrderRepository.Purchase purchase) {
        // Only called with a committed database order. Never a temporary purchase qualification.
        redis.opsForValue().set(buyerKey(purchase.voucherId(), purchase.userId()),
                Long.toString(purchase.orderId()), Duration.ofSeconds(Math.max(1, properties.getBuyerTtlSeconds())));
    }

    private static <T> DefaultRedisScript<T> script(String name, Class<T> type) {
        var script = new DefaultRedisScript<T>();
        script.setLocation(new ClassPathResource("lua/seckill-order/" + name + ".lua"));
        script.setResultType(type);
        return script;
    }
}
