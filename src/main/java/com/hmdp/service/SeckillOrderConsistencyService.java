package com.hmdp.service;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.utils.RedisConstants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class SeckillOrderConsistencyService {
    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_SENT = "SENT";
    public static final String STATUS_PERSISTED = "PERSISTED";
    public static final String STATUS_FAILED = "FAILED";
    private static final DefaultRedisScript<Long> COMPENSATE_SCRIPT;
    private static final DefaultRedisScript<Long> TRANSITION_STATUS_SCRIPT;

    static {
        COMPENSATE_SCRIPT = new DefaultRedisScript<>();
        COMPENSATE_SCRIPT.setLocation(new ClassPathResource("lua/seckill_compensate.lua"));
        COMPENSATE_SCRIPT.setResultType(Long.class);

        TRANSITION_STATUS_SCRIPT = new DefaultRedisScript<>();
        TRANSITION_STATUS_SCRIPT.setLocation(new ClassPathResource("lua/seckill_transition_status.lua"));
        TRANSITION_STATUS_SCRIPT.setResultType(Long.class);
    }

    private final StringRedisTemplate stringRedisTemplate;

    public SeckillOrderConsistencyService(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    public String pendingOrderKey(Long orderId) {
        return RedisConstants.SECKILL_PENDING_ORDER_KEY + orderId;
    }

    public boolean markSent(Long orderId) {
        return transitionStatus(orderId, STATUS_SENT, null, STATUS_PENDING);
    }

    public boolean markPersisted(Long orderId) {
        return transitionStatus(orderId, STATUS_PERSISTED, null, STATUS_PENDING, STATUS_SENT);
    }

    public void markPersistedAfterCommit(VoucherOrder voucherOrder) {
        Runnable marker = () -> markPersisted(voucherOrder.getId());
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            marker.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    marker.run();
                } catch (RuntimeException e) {
                    log.error("秒杀订单落库成功后更新 Redis pending 状态失败: orderId={}", voucherOrder.getId(), e);
                }
            }
        });
    }

    public boolean markFailed(Long orderId, String reason) {
        return transitionStatus(orderId, STATUS_FAILED, reason, STATUS_PENDING, STATUS_SENT);
    }

    public boolean compensateReservation(Long voucherId, Long userId, Long orderId, String reason) {
        return compensateReservation(voucherId, userId, orderId, reason, false);
    }

    /**
     * Compensate an extra reservation while retaining the one-user-one-order marker
     * because MySQL already contains another valid order for this user and voucher.
     */
    public boolean compensateDuplicateReservation(Long voucherId, Long userId, Long orderId, String reason) {
        return compensateReservation(voucherId, userId, orderId, reason, true);
    }

    private boolean compensateReservation(
            Long voucherId,
            Long userId,
            Long orderId,
            String reason,
            boolean keepPurchaseMarker) {
        String stockKey = RedisConstants.SECKILL_STOCK_KEY + voucherId;
        String orderKey = RedisConstants.SECKILL_ORDER_KEY + voucherId;
        String pendingKey = pendingOrderKey(orderId);

        Long result = stringRedisTemplate.execute(
                COMPENSATE_SCRIPT,
                List.of(stockKey, orderKey, pendingKey),
                userId.toString(),
                voucherId.toString(),
                orderId.toString(),
                reason,
                String.valueOf(TimeUnit.MINUTES.toSeconds(RedisConstants.SECKILL_PENDING_ORDER_TTL)),
                String.valueOf(System.currentTimeMillis()),
                keepPurchaseMarker ? "1" : "0");
        if (result == null) {
            throw new IllegalStateException("seckill compensation script returned null, orderId=" + orderId);
        }
        if (result == 2L) {
            log.warn("跳过秒杀补偿，订单已经持久化: orderId={}", orderId);
            return false;
        }
        if (result < 0L) {
            throw new IllegalStateException(
                    "seckill compensation rejected, orderId=" + orderId + ", result=" + result);
        }
        log.warn("秒杀预扣库存已补偿: orderId={}, userId={}, voucherId={}, reason={}",
                orderId, userId, voucherId, reason);
        return true;
    }

    public List<PendingSeckillOrder> scanStalePendingOrders(long staleSeconds, int maxKeys, int scanCount) {
        long cutoffMillis = System.currentTimeMillis() - TimeUnit.SECONDS.toMillis(staleSeconds);
        List<PendingSeckillOrder> result = new ArrayList<>();
        ScanOptions options = ScanOptions.scanOptions()
                .match(RedisConstants.SECKILL_PENDING_ORDER_KEY + "*")
                .count(Math.max(scanCount, 1))
                .build();

        try (Cursor<String> cursor = stringRedisTemplate.scan(options)) {
            while (cursor.hasNext() && result.size() < maxKeys) {
                String key = cursor.next();
                PendingSeckillOrder pendingOrder = parsePendingOrder(key);
                if (pendingOrder == null || !pendingOrder.isActive()) {
                    continue;
                }
                if (pendingOrder.updateTimeMillis() <= 0 || pendingOrder.updateTimeMillis() <= cutoffMillis) {
                    result.add(pendingOrder);
                }
            }
        }
        return result;
    }

    public boolean isOrderRecordedInRedis(Long voucherId, Long userId) {
        if (voucherId == null || userId == null) {
            return false;
        }
        Boolean member = stringRedisTemplate.opsForSet()
                .isMember(RedisConstants.SECKILL_ORDER_KEY + voucherId, userId.toString());
        return Boolean.TRUE.equals(member);
    }

    public void recordOrderInRedis(Long voucherId, Long userId) {
        if (voucherId == null || userId == null) {
            return;
        }
        stringRedisTemplate.opsForSet().add(RedisConstants.SECKILL_ORDER_KEY + voucherId, userId.toString());
    }

    public void warmupStockIfAbsent(Long voucherId, Integer stock) {
        if (voucherId == null || stock == null) {
            return;
        }
        stringRedisTemplate.opsForValue().setIfAbsent(
                RedisConstants.SECKILL_STOCK_KEY + voucherId,
                String.valueOf(stock));
    }

    public void warmupVoucherIfAbsent(
            Long voucherId,
            Integer stock,
            LocalDateTime beginTime,
            LocalDateTime endTime) {
        if (voucherId == null || stock == null || beginTime == null || endTime == null) {
            throw new IllegalArgumentException("invalid seckill voucher metadata");
        }
        warmupStockIfAbsent(voucherId, stock);
        ZoneId zoneId = ZoneId.systemDefault();
        stringRedisTemplate.opsForHash().putAll(
                RedisConstants.SECKILL_META_KEY + voucherId,
                Map.of(
                        RedisConstants.SECKILL_META_BEGIN_TIME_FIELD,
                        String.valueOf(beginTime.atZone(zoneId).toInstant().toEpochMilli()),
                        RedisConstants.SECKILL_META_END_TIME_FIELD,
                        String.valueOf(endTime.atZone(zoneId).toInstant().toEpochMilli())));
    }

    public PendingSeckillOrder getPendingOrder(Long orderId) {
        if (orderId == null) {
            return null;
        }
        return parsePendingOrder(pendingOrderKey(orderId));
    }

    private boolean transitionStatus(Long orderId, String status, String reason, String... allowedStatuses) {
        String pendingKey = pendingOrderKey(orderId);
        List<String> arguments = new ArrayList<>();
        arguments.add(orderId.toString());
        arguments.add(status);
        arguments.add(reason == null ? "" : reason);
        arguments.add(String.valueOf(TimeUnit.MINUTES.toSeconds(RedisConstants.SECKILL_PENDING_ORDER_TTL)));
        arguments.add(String.valueOf(System.currentTimeMillis()));
        arguments.addAll(List.of(allowedStatuses));
        Long result = stringRedisTemplate.execute(
                TRANSITION_STATUS_SCRIPT,
                List.of(pendingKey),
                arguments.toArray(Object[]::new));
        if (result == null) {
            throw new IllegalStateException("pending status script returned null, orderId=" + orderId);
        }
        if (result >= 0L) {
            return true;
        }
        log.warn("拒绝非法秒杀状态迁移: orderId={}, targetStatus={}, result={}", orderId, status, result);
        return false;
    }

    private PendingSeckillOrder parsePendingOrder(String key) {
        Map<Object, Object> entries = stringRedisTemplate.opsForHash().entries(key);
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        Long orderId = toLong(entries.get("orderId"));
        Long userId = toLong(entries.get("userId"));
        Long voucherId = toLong(entries.get("voucherId"));
        String status = toText(entries.get("status"));
        String reason = toText(entries.get("reason"));
        Long updateTime = toLong(entries.get("updateTime"));
        if (orderId == null || userId == null || voucherId == null || status == null) {
            log.warn("秒杀 pending 记录字段不完整，跳过对账: key={}, entries={}", key, entries);
            return null;
        }
        return new PendingSeckillOrder(
                key, orderId, userId, voucherId, status, updateTime == null ? 0L : updateTime, reason);
    }

    private Long toLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String toText(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    public record PendingSeckillOrder(
            String redisKey,
            Long orderId,
            Long userId,
            Long voucherId,
            String status,
            long updateTimeMillis,
            String reason) {

        public PendingSeckillOrder(
                String redisKey,
                Long orderId,
                Long userId,
                Long voucherId,
                String status,
                long updateTimeMillis) {
            this(redisKey, orderId, userId, voucherId, status, updateTimeMillis, null);
        }

        boolean isActive() {
            return STATUS_PENDING.equals(status) || STATUS_SENT.equals(status);
        }
    }
}
