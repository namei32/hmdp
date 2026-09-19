package com.hmdp.purchase;

import com.hmdp.dto.Result;
import com.hmdp.ratelimit.annotation.RateLimit;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class PurchaseController {
    private final PurchaseApplication application;
    private final PurchaseFailures failures;
    private final ReservationCoordinator reservations;
    @PostMapping("/seckill/{voucherId}/requests")
    @RateLimit(keyPrefix="purchase:submit",bucketCapacity=10,replenishRate=5D,windowSeconds=5,windowThreshold=10)
    public Result submit(@PathVariable Long voucherId,@RequestHeader("Idempotency-Key") String requestId) {
        return application.place(voucherId,requestId);
    }
    @GetMapping("/seckill/requests/{requestId}")
    @RateLimit(keyPrefix="purchase:result",bucketCapacity=10,replenishRate=5D,windowSeconds=10,windowThreshold=30)
    public Result result(@PathVariable String requestId) { return application.result(requestId); }
    @PostMapping("/seckill/{voucherId}/requests/{requestId}/cancel")
    @RateLimit(keyPrefix="purchase:cancel",bucketCapacity=5,replenishRate=1D,windowSeconds=10,windowThreshold=10)
    public Result cancel(@PathVariable long voucherId,@PathVariable String requestId) { return application.cancel(voucherId,requestId); }
    @PostMapping("/merchant/shops/{shopId}/vouchers/{voucherId}/reservation-recovery")
    public Result recover(@PathVariable long shopId,@PathVariable long voucherId) {
        return Result.ok(java.util.Map.of("epoch",Long.toString(reservations.recover(shopId,voucherId))));
    }
    @GetMapping("/merchant/shops/{shopId}/purchase-failures")
    public Result failures(@PathVariable long shopId) { return Result.ok(failures.list(shopId)); }
    @PostMapping("/merchant/shops/{shopId}/purchase-failures/{id}/replay")
    @RateLimit(keyPrefix="purchase:replay",bucketCapacity=5,replenishRate=1D,windowSeconds=10,windowThreshold=5)
    public Result replay(@PathVariable long shopId,@PathVariable long id) {
        failures.replay(shopId,id); return Result.ok();
    }
}
