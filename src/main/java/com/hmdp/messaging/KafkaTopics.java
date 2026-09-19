package com.hmdp.messaging;

public final class KafkaTopics {

    public static final String BLOG_PUBLISHED = "blog.published";
    public static final String BLOG_PUBLISHED_DLT = "blog.published.dlt";
    public static final String BLOG_LIKED = "blog.liked";
    public static final String BLOG_LIKED_DLT = "blog.liked.dlt";
    public static final String SECKILL_ORDER = "seckill.order";
    public static final String SECKILL_ORDER_DLT = "seckill.order.dlt";
    public static final String SECKILL_TASK = "seckill.order.task.v1";
    public static final String SECKILL_TASK_DLT = "seckill.order.task.v1.dlt";
    public static final String SECKILL_ORDER_CREATED = "seckill.order.created.v2";
    public static final String DB_CHANGE = "db.change";
    public static final String DB_CHANGE_DLT = "db.change.dlt";
    public static final String COUPON_ORDER_EVENTS = "coupon.order.lifecycle.v1";
    private KafkaTopics() {
    }
}
