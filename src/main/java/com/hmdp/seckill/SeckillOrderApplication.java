package com.hmdp.seckill;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hmdp.dto.Result;
import com.hmdp.dto.SeckillOrderStatusDTO;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import static com.hmdp.seckill.SeckillOrderCache.Status;
import static com.hmdp.seckill.SeckillOrderRepository.Purchase;

@Slf4j
@Service
public class SeckillOrderApplication {
    public record OrderObserved(Purchase purchase) {}

    private final SeckillOrderRepository repository;
    private final SeckillOrderTransaction transaction;
    private final SeckillOrderCache cache;
    private final ApplicationEventPublisher events;
    private final Semaphore orders;
    private final Semaphore queries;
    // Single-flight cold metadata loads, including negative results.
    private final Cache<Long, Optional<SeckillOrderRepository.Inventory>> metadataLoads = Caffeine.newBuilder()
            .maximumSize(10_000).expireAfterWrite(Duration.ofMillis(250)).build();

    public SeckillOrderApplication(SeckillOrderRepository repository, SeckillOrderTransaction transaction,
                                   SeckillOrderCache cache, SeckillOrderProperties properties,
                                   ApplicationEventPublisher events) {
        this.repository = repository;
        this.transaction = transaction;
        this.cache = cache;
        this.events = events;
        orders = new Semaphore(Math.max(1, properties.getMaxConcurrentOrders()));
        queries = new Semaphore(Math.max(1, properties.getMaxConcurrentQueries()));
    }

    public Result place(Long voucherId, String idempotencyKey) {
        if (UserHolder.getUser() == null) return Result.fail("请先登录");
        if (voucherId == null || voucherId <= 0) return Result.fail("优惠券不存在");
        long userId = UserHolder.getUser().getId();
        String requestId;
        try {
            requestId = idempotencyKey == null ? UUID.randomUUID().toString() : UUID.fromString(idempotencyKey).toString();
            if (idempotencyKey != null && !requestId.equalsIgnoreCase(idempotencyKey))
                return Result.fail("Idempotency-Key 必须是标准 UUID");
        } catch (IllegalArgumentException invalid) {
            return Result.fail("Idempotency-Key 必须是标准 UUID");
        }
        long orderId = orderId(userId, voucherId, requestId);
        boolean acquired = false;
        try {
            var decision = cache.inspect(voucherId, userId, true);
            if (decision.status() == Status.PURCHASED) return Result.ok(decision.orderId().toString());
            if (decision.status() != Status.ALLOW && decision.status() != Status.MISS)
                return rejected(decision.status());
            acquired = orders.tryAcquire();
            if (!acquired) return rejected(Status.BUSY);
            if (decision.status() == Status.MISS) {
                var snapshot = metadataLoads.get(voucherId, id -> Optional.ofNullable(repository.inventory(id)));
                if (snapshot.isEmpty()) return Result.fail("秒杀优惠券不存在");
                cache.warm(snapshot.get());
                decision = cache.inspect(voucherId, userId, false);
                if (decision.status() == Status.PURCHASED) return Result.ok(decision.orderId().toString());
                if (decision.status() != Status.ALLOW) return rejected(decision.status());
            }
            Purchase purchase = transaction.confirm(new Purchase(orderId, userId, voucherId));
            observed(purchase);
            // Scalar string ID is kept for existing clients. Success now means DB commit.
            return Result.ok(Long.toString(purchase.orderId()));
        } catch (SeckillOrderTransaction.Unavailable unavailable) {
            metadataLoads.invalidate(voucherId);
            // This exception proves the entire order transaction rolled back.
            try {
                var snapshot = repository.inventory(voucherId);
                if (snapshot == null) return Result.fail("秒杀优惠券不存在");
                try { cache.warm(snapshot); } catch (RuntimeException ignored) { }
                if (snapshot.observedMillis() < snapshot.beginMillis()) return rejected(Status.NOT_STARTED);
                if (snapshot.observedMillis() >= snapshot.endMillis()) return rejected(Status.ENDED);
                return rejected(snapshot.stock() <= 0 ? Status.SOLD_OUT : Status.BUSY);
            } catch (RuntimeException lookupFailure) {
                return Result.fail("本次下单未成立，请稍后重试");
            }
        } catch (RuntimeException unknown) {
            // A timeout never authorizes a stock refund.
            log.warn("seckill result requires lookup: orderId={}, voucherId={}", orderId, voucherId, unknown);
            return new Result(false, "请求结果待确认，请查询购买结果或使用原请求标识重试",
                    new SeckillOrderStatusDTO(orderId, "UNKNOWN", "请按优惠券查询购买结果", null), null);
        } finally {
            if (acquired) orders.release();
        }
    }

    public Result status(Long orderId) {
        if (UserHolder.getUser() == null) return Result.fail("请先登录");
        if (orderId == null || orderId <= 0) return Result.fail("订单不存在");
        if (!queries.tryAcquire()) return rejected(Status.BUSY);
        try {
            Purchase purchase = repository.purchase(orderId);
            if (purchase == null) return unknownResult(orderId);
            if (purchase.userId() != UserHolder.getUser().getId()) return Result.fail("订单不存在");
            observed(purchase);
            return Result.ok(dto(purchase));
        } finally { queries.release(); }
    }

    public Result resultByVoucher(Long voucherId) {
        if (UserHolder.getUser() == null) return Result.fail("请先登录");
        if (voucherId == null || voucherId <= 0) return Result.fail("优惠券不存在");
        if (!queries.tryAcquire()) return rejected(Status.BUSY);
        try {
            Purchase purchase = repository.userPurchase(UserHolder.getUser().getId(), voucherId);
            if (purchase == null) return unknownResult(null);
            observed(purchase);
            return Result.ok(dto(purchase));
        } finally { queries.release(); }
    }

    public Result cancel(Long orderId) {
        // No durable PENDING state exists. Never claim cancellation of an in-flight commit.
        Result result = status(orderId);
        if (!Boolean.TRUE.equals(result.getSuccess())) return result;
        return new Result(false, "请查询购买结果；已创建的未支付订单可在订单页关闭", result.getData(), null);
    }

    private void observed(Purchase purchase) {
        try { events.publishEvent(new OrderObserved(purchase)); }
        catch (RuntimeException ignored) { /* Durable outbox polling remains the fallback. */ }
    }

    private static SeckillOrderStatusDTO dto(Purchase purchase) {
        return new SeckillOrderStatusDTO(purchase.orderId(), "SUCCEEDED", "订单已创建", null);
    }

    private static Result unknownResult(Long orderId) {
        return Result.ok(new SeckillOrderStatusDTO(orderId, "UNKNOWN",
                "暂未查到已提交订单，请保留原请求标识后重试；此状态不代表下单失败", null));
    }

    private static Result rejected(Status status) {
        return Result.fail(switch (status) {
            case SOLD_OUT -> "库存不足；已提交过请求可查询购买结果";
            case NOT_STARTED -> "秒杀尚未开始";
            case ENDED -> "秒杀已经结束；已提交过请求可查询购买结果";
            default -> "请求繁忙，请稍后重试";
        });
    }

    public static long orderId(long user, long voucher, String request) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((user + ":" + voucher + ":" + request).getBytes(StandardCharsets.UTF_8));
            long id = ByteBuffer.wrap(digest).getLong() & Long.MAX_VALUE;
            return id == 0 ? 1 : id;
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
