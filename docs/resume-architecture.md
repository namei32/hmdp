# 简历能力与当前代码映射

以优惠券秒杀和交易闭环作为主线，不把可选组件全部堆成独立亮点。完整项目分析见 [STAR 分析](seckill-star-analysis.md)，可直接使用的简历见 [resume.md](resume.md)。

| 能力 | 实现 | 证据 |
|---|---|---|
| Lua 原子预占与一人一份有效资格 | ReservationCache、lua/reservation/reserve.lua | 80 用户竞争 10 份；重复请求不重复扣减；错误 key 类型先于写操作拒绝 |
| Kafka 异步建单 | PurchaseApplication、ReservationWorker、PurchaseConsumer | ACK 受理、发送确认丢失补发、停止消费者后恢复、完整 HTTP 并发测量 |
| MySQL 业务幂等与库存安全 | PurchaseProcessor、PurchaseRequestRepository、生成列有效订单唯一键 | 同消息重放、同用户不同请求、事务回滚、库存不足暂停、增量迁移测试 |
| Outbox 与占用释放 | ReservationLedger、ReservationCoordinator、SeckillOrderWorker | 取消与建单竞争、释放确认丢失、旧确认不复活已释放占用 |
| Redis 故障恢复 | 活动 epoch、run_id 校验、库存守恒及关闭事件水位 | key 丢失、进程身份变化模拟、版本切换、旧消息隔离、已关订单不重复回补 |
| 失败审计与原 ID 重放 | PurchaseFailures、PurchaseKafkaConfiguration | DLT 可靠投递、原始消息保存、跨商家重放拒绝 |
| 商家授权与订单快照 | MerchantAccess、VoucherServiceImpl、SeckillOrderRepository | 匿名/跨商家拒绝，价格变更不改变订单快照 |
| 支付/关单/核销 | CouponOrderService、CouponTradeRepository、MockPaymentGateway | 回调幂等、关闭竞争、迟到扣款退款、取消后重买、核销唯一记录 |
| 热点查询缓存 | CacheClient、CacheInvalidationPublisher/Subscriber、CatalogCacheTasks | 锁归属、失效代数、回填竞态、40 并发冷读合并回源 |
| 交付与复现 | scripts/test-seckill.sh、collect-reservation-evidence.py | 真实中间件隔离测试、前端行为检查、源码摘要与测量 JSON |

当前订单未分库分表；ShardingSphere 是可选优惠券模板分片。Canal 是元数据变更与缓存通知，不是 Redis 预占库存恢复器。AI 客服是可选查询能力，不参与建单决策。旧秒杀的吞吐数据不能替代本次链路的实测数据。
