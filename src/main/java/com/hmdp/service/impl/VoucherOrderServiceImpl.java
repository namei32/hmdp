package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.dto.SeckillOrderStatusDTO;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.messaging.KafkaTopics;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.service.MessageOutboxService;
import com.hmdp.service.SeckillOrderConsistencyService;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder>
        implements IVoucherOrderService {
    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;

    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("lua/seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    private final ISeckillVoucherService seckillVoucherService;
    private final RedisIdWorker redisIdWorker;
    private final StringRedisTemplate stringRedisTemplate;
    private final MessageOutboxService messageOutboxService;
    private final SeckillOrderConsistencyService seckillOrderConsistencyService;

    public VoucherOrderServiceImpl(
            ISeckillVoucherService seckillVoucherService,
            RedisIdWorker redisIdWorker,
            StringRedisTemplate stringRedisTemplate,
            MessageOutboxService messageOutboxService,
            SeckillOrderConsistencyService seckillOrderConsistencyService) {
        this.seckillVoucherService = seckillVoucherService;
        this.redisIdWorker = redisIdWorker;
        this.stringRedisTemplate = stringRedisTemplate;
        this.messageOutboxService = messageOutboxService;
        this.seckillOrderConsistencyService = seckillOrderConsistencyService;
    }

    @Override
    public Result addOrder(Long voucherId) {
        Long userId = UserHolder.getUser().getId();
        long orderId = redisIdWorker.nextId("order");
        Long result = executeSeckillScript(voucherId, userId, orderId);
        if (result != null && result == 3L) {
            if (!warmupVoucher(voucherId)) {
                return Result.fail("秒杀优惠券不存在");
            }
            result = executeSeckillScript(voucherId, userId, orderId);
        }
        Result rejected = resolveRejectedResult(result);
        if (rejected != null) {
            return rejected;
        }

        VoucherOrder voucherOrder = new VoucherOrder();
        voucherOrder.setId(orderId);
        voucherOrder.setUserId(userId);
        voucherOrder.setVoucherId(voucherId);

        try {
            messageOutboxService.enqueue(KafkaTopics.SECKILL_ORDER, String.valueOf(orderId), voucherOrder);
            log.info("秒杀订单消息已写入 outbox: orderId={}", orderId);
        } catch (RuntimeException e) {
            log.error("秒杀订单消息写入 outbox 失败，准备补偿 Redis 预扣库存: orderId={}", orderId, e);
            compensateAfterOutboxFailure(voucherId, userId, orderId);
            return Result.fail("秒杀排队失败，请稍后重试");
        }

        return Result.ok(orderId);
    }

    private Long executeSeckillScript(Long voucherId, Long userId, long orderId) {
        String stockKey = RedisConstants.SECKILL_STOCK_KEY + voucherId;
        String orderKey = RedisConstants.SECKILL_ORDER_KEY + voucherId;
        String pendingKey = seckillOrderConsistencyService.pendingOrderKey(orderId);
        String metaKey = RedisConstants.SECKILL_META_KEY + voucherId;
        return stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                List.of(stockKey, orderKey, pendingKey, metaKey),
                voucherId.toString(),
                userId.toString(),
                String.valueOf(orderId),
                String.valueOf(TimeUnit.MINUTES.toSeconds(RedisConstants.SECKILL_PENDING_ORDER_TTL)),
                String.valueOf(System.currentTimeMillis()));
    }

    private boolean warmupVoucher(Long voucherId) {
        SeckillVoucher voucher = seckillVoucherService.getById(voucherId);
        if (voucher == null || voucher.getStock() == null
                || voucher.getBeginTime() == null || voucher.getEndTime() == null) {
            return false;
        }
        seckillOrderConsistencyService.warmupVoucherIfAbsent(
                voucherId,
                voucher.getStock(),
                voucher.getBeginTime(),
                voucher.getEndTime());
        return true;
    }

    private Result resolveRejectedResult(Long result) {
        if (result == null) {
            return Result.fail("秒杀请求处理失败");
        }
        return switch (result.intValue()) {
            case 0 -> null;
            case 1 -> Result.fail("库存不足");
            case 2 -> Result.fail("不能重复下单");
            case 3 -> Result.fail("秒杀数据尚未就绪，请稍后重试");
            case 4 -> Result.fail("秒杀尚未开始");
            case 5 -> Result.fail("秒杀已经结束");
            default -> Result.fail("秒杀请求处理失败");
        };
    }

    @Override
    public Result queryOrderStatus(Long orderId) {
        if (orderId == null || orderId <= 0 || UserHolder.getUser() == null) {
            return Result.fail("订单不存在");
        }
        Long currentUserId = UserHolder.getUser().getId();
        VoucherOrder order = getById(orderId);
        if (order != null) {
            if (!currentUserId.equals(order.getUserId())) {
                return Result.fail("订单不存在");
            }
            return Result.ok(new SeckillOrderStatusDTO(
                    orderId, SeckillOrderConsistencyService.STATUS_PERSISTED, "订单已创建", null));
        }

        SeckillOrderConsistencyService.PendingSeckillOrder pendingOrder =
                seckillOrderConsistencyService.getPendingOrder(orderId);
        if (pendingOrder == null || !currentUserId.equals(pendingOrder.userId())) {
            return Result.fail("订单不存在");
        }
        return Result.ok(new SeckillOrderStatusDTO(
                orderId,
                pendingOrder.status(),
                describePendingStatus(pendingOrder.status()),
                pendingOrder.reason()));
    }

    private String describePendingStatus(String status) {
        return switch (status) {
            case SeckillOrderConsistencyService.STATUS_PENDING -> "请求已受理，等待消息发送";
            case SeckillOrderConsistencyService.STATUS_SENT -> "消息已发送，等待订单创建";
            case SeckillOrderConsistencyService.STATUS_PERSISTED -> "订单已创建";
            case SeckillOrderConsistencyService.STATUS_FAILED -> "订单创建失败，库存已释放";
            default -> "订单状态未知";
        };
    }

    @Override
    public VoucherOrder findByUserIdAndVoucherId(Long userId, Long voucherId) {
        return lambdaQuery()
                .eq(VoucherOrder::getUserId, userId)
                .eq(VoucherOrder::getVoucherId, voucherId)
                .last("LIMIT 1")
                .one();
    }

    private void compensateAfterOutboxFailure(Long voucherId, Long userId, Long orderId) {
        try {
            seckillOrderConsistencyService.compensateReservation(voucherId, userId, orderId, "OUTBOX_SAVE_FAILED");
        } catch (RuntimeException compensationFailure) {
            log.error("秒杀订单消息写入 outbox 失败后的 Redis 补偿也失败: orderId={}", orderId, compensationFailure);
        }
    }

    @Override
    @Transactional
    public Result createVoucherOrder(Long voucherId) {
        Long userId = UserHolder.getUser().getId();
        Long count = query().eq("user_id", userId)
                .eq("voucher_id", voucherId).count();
        if (count > 0) {
            return Result.fail("用户已购买");
        }
        boolean success = seckillVoucherService.decrementStock(voucherId);
        if (!success) {
            return Result.fail("库存不足");
        }
        VoucherOrder voucherOrder = new VoucherOrder();
        long orderId = redisIdWorker.nextId("order");
        voucherOrder.setId(orderId);
        voucherOrder.setUserId(userId);
        voucherOrder.setVoucherId(voucherId);
        if (!save(voucherOrder)) {
            throw new IllegalStateException("voucher order save returned false, orderId=" + orderId);
        }
        return Result.ok(orderId);
    }
}
