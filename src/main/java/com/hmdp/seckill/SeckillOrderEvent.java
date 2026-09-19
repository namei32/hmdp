package com.hmdp.seckill;

/** A versioned fact; event identity is distinct from the order aggregate identity. */
public record SeckillOrderEvent(String eventId,String orderId,String userId,String voucherId,
                                String eventType,String orderVersion,int orderStatus) {
    public static SeckillOrderEvent from(SeckillOrderRepository.Delivery delivery) {
        var purchase=delivery.purchase();
        return new SeckillOrderEvent(Long.toString(delivery.eventId()),Long.toString(purchase.orderId()),
                Long.toString(purchase.userId()),Long.toString(purchase.voucherId()),delivery.eventType(),
                Long.toString(delivery.version()),delivery.orderStatus());
    }
}
