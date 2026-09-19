package com.hmdp.controller;


import com.hmdp.dto.Result;
import com.hmdp.ratelimit.annotation.RateLimit;
import com.hmdp.service.IVoucherOrderService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestHeader;

/**
 * <p>
 *  前端控制器
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@RestController
@RequestMapping("/voucher-order")
public class VoucherOrderController {
    private final IVoucherOrderService voucherOrderService;

    public VoucherOrderController(IVoucherOrderService voucherOrderService) {
        this.voucherOrderService = voucherOrderService;
    }

    @PostMapping("seckill/{id}")
    @RateLimit(
            keyPrefix = "seckill:order",
            bucketCapacity = 40,
            replenishRate = 20D,
            windowSeconds = 5,
            windowThreshold = 10,
            blacklistThreshold = 15,
            blacklistSeconds = 600
    )
    public Result seckillVoucher(@PathVariable("id") Long voucherId,
                                 @RequestHeader(value = "Idempotency-Key", required = false) String requestId) {
        return voucherOrderService.addOrder(voucherId, requestId);
    }

    @GetMapping("status/{orderId}")
    @RateLimit(keyPrefix = "seckill:result", bucketCapacity = 10, replenishRate = 5D,
            windowSeconds = 10, windowThreshold = 30)
    public Result querySeckillOrderStatus(@PathVariable("orderId") Long orderId) {
        return voucherOrderService.queryOrderStatus(orderId);
    }

    @GetMapping("seckill/{id}/result")
    @RateLimit(keyPrefix = "seckill:result", bucketCapacity = 10, replenishRate = 5D,
            windowSeconds = 10, windowThreshold = 30)
    public Result querySeckillOrderResult(@PathVariable("id") Long voucherId) {
        return voucherOrderService.queryOrderResult(voucherId);
    }

    @PostMapping("{orderId}/cancel")
    @RateLimit(keyPrefix = "seckill:result", bucketCapacity = 10, replenishRate = 5D,
            windowSeconds = 10, windowThreshold = 30)
    public Result cancelSeckillOrder(@PathVariable("orderId") Long orderId) {
        return voucherOrderService.cancelOrder(orderId);
    }
}
