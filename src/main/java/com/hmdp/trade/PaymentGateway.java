package com.hmdp.trade;

public interface PaymentGateway {
    record Receipt(String paymentNo, String tradeNo, long amount, String state) {}
    Receipt capture(CouponTradeRepository.Payment payment);
    Receipt find(String paymentNo);
    void refund(String paymentNo, String refundNo, long amount);
}
