package com.hmdp.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.dto.Result;
import com.hmdp.merchant.MerchantAccess;
import com.hmdp.ratelimit.annotation.RateLimit;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class CouponTradeController {
    private final CouponOrderService orders;
    private final MerchantAccess merchants;
    private final PaymentCallbackVerifier callbacks;
    private final ObjectMapper mapper;

    @GetMapping("/orders")
    @RateLimit(keyPrefix="orders:read",bucketCapacity=20,replenishRate=10)
    public Result list(@RequestParam(required=false) Long beforeId,@RequestParam(defaultValue="20") int size) {
        return Result.ok(orders.list(beforeId,size));
    }
    @GetMapping("/orders/{id}")
    @RateLimit(keyPrefix="orders:read",bucketCapacity=20,replenishRate=10)
    public Result detail(@PathVariable long id) { return Result.ok(orders.detail(id)); }

    @PostMapping("/orders/{id}/payment")
    @RateLimit(keyPrefix="orders:change",bucketCapacity=10,replenishRate=5)
    public Result pay(@PathVariable long id) { return Result.ok(orders.startPayment(id)); }

    @PostMapping("/orders/{id}/close")
    @RateLimit(keyPrefix="orders:change",bucketCapacity=10,replenishRate=5)
    public Result close(@PathVariable long id) { return Result.ok(orders.close(id)); }

    @PostMapping("/payments/{paymentNo}/simulate")
    @RateLimit(keyPrefix="orders:change",bucketCapacity=10,replenishRate=5)
    public Result simulate(@PathVariable String paymentNo) { return Result.ok(orders.simulatePayment(paymentNo)); }

    @PostMapping("/payments/callback")
    public Result callback(@RequestHeader(value="X-Payment-Timestamp",required=false) String timestamp,
                           @RequestHeader(value="X-Payment-Signature",required=false) String signature,
                           @RequestBody String body) {
        if (body.length()>4096) throw new TradeException(400,"回调过大");
        callbacks.verify(body,timestamp,signature);
        try { orders.notification(mapper.readValue(body,CouponOrderService.PaymentNotification.class)); }
        catch (JsonProcessingException invalid) { throw new TradeException(400,"回调参数无效"); }
        return Result.ok();
    }
    @GetMapping("/merchant/shops")
    public Result shops() { return Result.ok(merchants.shops()); }

    public record RedeemRequest(String code) {}
    @PostMapping("/merchant/shops/{shopId}/redemptions")
    @RateLimit(keyPrefix="merchant:redeem",bucketCapacity=10,replenishRate=5)
    public Result redeem(@PathVariable long shopId,@RequestBody RedeemRequest request) {
        return Result.ok(orders.redeem(shopId,request.code()));
    }
}
