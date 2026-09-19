# 当前优惠券抢购链路

当前入口为 Redis Lua 预占 → Kafka v2 请求 → MySQL 幂等建单与 Outbox → Redis 确认/释放。

- [完整实现、数据变化、故障恢复与迁移](redis-reservation-chain.md)
- [测试与性能样本](redis-reservation-validation.md)
- [此前不预扣 Redis 的历史方案](archive/kafka-purchase-no-reservation-20260918.md)
