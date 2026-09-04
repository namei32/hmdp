package com.hmdp.messaging;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.service.SeckillOrderConsistencyService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class SeckillOrderDltListener {

    private final SeckillOrderConsistencyService seckillOrderConsistencyService;
    private final IVoucherOrderService voucherOrderService;

    public SeckillOrderDltListener(
            SeckillOrderConsistencyService seckillOrderConsistencyService,
            IVoucherOrderService voucherOrderService) {
        this.seckillOrderConsistencyService = seckillOrderConsistencyService;
        this.voucherOrderService = voucherOrderService;
    }

    @KafkaListener(topics = KafkaTopics.SECKILL_ORDER_DLT, groupId = "hmdp-seckill-dlt")
    public void handleDeadLetter(VoucherOrder voucherOrder) {
        if (voucherOrder == null || voucherOrder.getId() == null
                || voucherOrder.getUserId() == null || voucherOrder.getVoucherId() == null) {
            log.error("非法秒杀消息进入死信队列，无法自动补偿: payload={}", voucherOrder);
            return;
        }
        log.error("秒杀订单进入死信队列，开始核验最终状态: orderId={}, userId={}, voucherId={}",
                voucherOrder.getId(), voucherOrder.getUserId(), voucherOrder.getVoucherId());

        VoucherOrder sameIdOrder = voucherOrderService.getById(voucherOrder.getId());
        if (sameIdOrder != null) {
            if (sameOrder(sameIdOrder, voucherOrder)) {
                log.warn("DLT 对应订单已落库，不执行补偿: orderId={}", voucherOrder.getId());
                seckillOrderConsistencyService.recordOrderInRedis(
                        voucherOrder.getVoucherId(), voucherOrder.getUserId());
                seckillOrderConsistencyService.markPersisted(voucherOrder.getId());
            } else {
                log.error("DLT 消息与同 orderId 数据不一致，转人工核查: orderId={}", voucherOrder.getId());
            }
            return;
        }

        VoucherOrder existingUserOrder = voucherOrderService.findByUserIdAndVoucherId(
                voucherOrder.getUserId(), voucherOrder.getVoucherId());
        if (existingUserOrder != null) {
            log.warn("DLT 对应用户已有另一笔有效订单，仅补偿当前额外预扣: currentOrderId={}, existingOrderId={}",
                    voucherOrder.getId(), existingUserOrder.getId());
            seckillOrderConsistencyService.compensateDuplicateReservation(
                    voucherOrder.getVoucherId(),
                    voucherOrder.getUserId(),
                    voucherOrder.getId(),
                    "CONSUMER_DLT_DUPLICATE_USER_VOUCHER");
            return;
        }

        seckillOrderConsistencyService.compensateReservation(
                voucherOrder.getVoucherId(),
                voucherOrder.getUserId(),
                voucherOrder.getId(),
                "CONSUMER_DLT");
    }

    private boolean sameOrder(VoucherOrder left, VoucherOrder right) {
        return left.getId().equals(right.getId())
                && left.getUserId().equals(right.getUserId())
                && left.getVoucherId().equals(right.getVoucherId());
    }
}
