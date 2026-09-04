package com.hmdp.messaging;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.service.SeckillOrderConsistencyService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Component
public class SeckillOrderListener {

    private final IVoucherOrderService voucherOrderService;
    private final ISeckillVoucherService seckillVoucherService;
    private final SeckillOrderConsistencyService seckillOrderConsistencyService;

    public SeckillOrderListener(
            IVoucherOrderService voucherOrderService,
            ISeckillVoucherService seckillVoucherService,
            SeckillOrderConsistencyService seckillOrderConsistencyService) {
        this.voucherOrderService = voucherOrderService;
        this.seckillVoucherService = seckillVoucherService;
        this.seckillOrderConsistencyService = seckillOrderConsistencyService;
    }

    @KafkaListener(topics = KafkaTopics.SECKILL_ORDER, groupId = "hmdp-seckill")
    @Transactional
    public void handleSeckillOrder(VoucherOrder voucherOrder) {
        validateMessage(voucherOrder);
        log.info("收到秒杀订单消息: orderId={}, userId={}, voucherId={}",
                voucherOrder.getId(), voucherOrder.getUserId(), voucherOrder.getVoucherId());

        Long userId = voucherOrder.getUserId();
        Long voucherId = voucherOrder.getVoucherId();

        VoucherOrder orderWithSameId = voucherOrderService.getById(voucherOrder.getId());
        if (orderWithSameId != null) {
            if (!sameOrder(orderWithSameId, voucherOrder)) {
                throw new IllegalStateException("order id collision, orderId=" + voucherOrder.getId());
            }
            log.info("秒杀订单已存在，按幂等成功处理: orderId={}", voucherOrder.getId());
            seckillOrderConsistencyService.markPersistedAfterCommit(voucherOrder);
            return;
        }

        SeckillOrderConsistencyService.PendingSeckillOrder pendingOrder =
                seckillOrderConsistencyService.getPendingOrder(voucherOrder.getId());
        if (pendingOrder != null) {
            if (!samePendingOrder(pendingOrder, voucherOrder)) {
                throw new IllegalStateException("pending order payload mismatch, orderId=" + voucherOrder.getId());
            }
            if (SeckillOrderConsistencyService.STATUS_FAILED.equals(pendingOrder.status())) {
                log.warn("秒杀预约已经补偿，丢弃迟到消息: orderId={}", voucherOrder.getId());
                return;
            }
            if (SeckillOrderConsistencyService.STATUS_PERSISTED.equals(pendingOrder.status())) {
                throw new IllegalStateException(
                        "pending is persisted but database order is missing, orderId=" + voucherOrder.getId());
            }
        }

        VoucherOrder existingUserOrder = voucherOrderService.findByUserIdAndVoucherId(userId, voucherId);
        if (existingUserOrder != null) {
            log.warn("用户已有另一笔秒杀订单，补偿当前重复预约: currentOrderId={}, existingOrderId={}",
                    voucherOrder.getId(), existingUserOrder.getId());
            seckillOrderConsistencyService.compensateDuplicateReservation(
                    voucherId, userId, voucherOrder.getId(), "USER_VOUCHER_ALREADY_ORDERED");
            return;
        }

        boolean success = seckillVoucherService.decrementStock(voucherId);
        if (!success) {
            log.warn("优惠券 {} 数据库库存不足，准备补偿 Redis 预扣库存", voucherId);
            seckillOrderConsistencyService.compensateReservation(
                    voucherId, userId, voucherOrder.getId(), "DB_STOCK_NOT_ENOUGH");
            return;
        }

        try {
            if (!voucherOrderService.save(voucherOrder)) {
                throw new IllegalStateException("voucher order save returned false, orderId=" + voucherOrder.getId());
            }
        } catch (DuplicateKeyException e) {
            log.warn("秒杀订单并发重复写入，唯一索引已拦截并交给 Kafka 重试: orderId={}, userId={}, voucherId={}",
                    voucherOrder.getId(), userId, voucherId);
            throw e;
        }
        seckillOrderConsistencyService.markPersistedAfterCommit(voucherOrder);
        log.info("秒杀订单入库成功: orderId={}", voucherOrder.getId());
    }

    private void validateMessage(VoucherOrder voucherOrder) {
        if (voucherOrder == null || voucherOrder.getId() == null
                || voucherOrder.getUserId() == null || voucherOrder.getVoucherId() == null) {
            throw new IllegalArgumentException("invalid seckill order message");
        }
    }

    private boolean sameOrder(VoucherOrder left, VoucherOrder right) {
        return left.getId().equals(right.getId())
                && left.getUserId().equals(right.getUserId())
                && left.getVoucherId().equals(right.getVoucherId());
    }

    private boolean samePendingOrder(
            SeckillOrderConsistencyService.PendingSeckillOrder pendingOrder,
            VoucherOrder voucherOrder) {
        return pendingOrder.orderId().equals(voucherOrder.getId())
                && pendingOrder.userId().equals(voucherOrder.getUserId())
                && pendingOrder.voucherId().equals(voucherOrder.getVoucherId());
    }
}
