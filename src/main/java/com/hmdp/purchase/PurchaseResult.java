package com.hmdp.purchase;

public record PurchaseResult(String requestId, String status, String orderId, String reason, String description) {
    public static PurchaseResult accepted(String id) {
        return new PurchaseResult(id, "ACCEPTED", null, null, "抢购请求已受理，正在创建订单");
    }
    public static PurchaseResult unknown(String id) {
        return new PurchaseResult(id, "UNKNOWN", null, null, "结果待确认，请保留原请求标识查询或重试");
    }
    public static PurchaseResult success(String id, long orderId) {
        return new PurchaseResult(id, "SUCCEEDED", Long.toString(orderId), null, "订单已创建，请查看订单状态");
    }
}
