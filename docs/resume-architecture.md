# 简历能力与代码映射

本页仅记录当前项目已落地的关键链路，避免简历描述与代码实现脱节。

| 简历表述 | 代码入口 |
| --- | --- |
| 责任链校验商家秒杀券创建参数 | `SeckillVoucherCreateValidationChain` 按 `@Order` 执行必填、库存和时间校验；`VoucherServiceImpl#addSeckillVoucher` 在持久化前调用。 |
| AOP + Redisson 防重复提交 | `@NoRepeatSubmit` 与 `NoRepeatSubmitAspect` 使用用户 ID（匿名时 IP）和 SpEL 业务键生成 Redisson `RLock` 执行锁，并以带 TTL 的成功/未知状态标记控制重复请求；优惠券创建和秒杀下单接口均已接入。 |
| 布隆过滤器、双重判定锁、空值缓存 | `ShopServiceImpl#queryShopById` 先检查 Redisson Bloom Filter，`CacheClient#queryWithMutex` 在缓存未命中时获取互斥锁后再次读缓存，并对不存在记录写入短 TTL 空值。 |
| Canal Binlog 异步通知与写后查询 | `CanalBinlogListener` 解析 `tb_shop`/`tb_voucher` 行变更；`CanalWriteAfterQueryService` 回查主库快照后通过 `MessageOutboxService` 投递 `db.change`，并广播缓存失效。 |
| ShardingSphere 优惠券模板分库分表 | `CouponTemplate` 使用逻辑表 `tb_coupon_template`；`CouponTemplateShardingAlgorithm` 根据 `merchant_id` 的不同哈希位稳定、均衡地选择库和表，避免同键取模造成半数分片闲置；完整规则位于 `sharding-jdbc.yaml`，通过 `application-sharding.yaml` 的 JDBC Driver 接入。 |
| Lua 原子扣库存、Kafka 解耦下单 | `lua/seckill.lua` 原子扣减库存并记录用户领取状态，`VoucherOrderServiceImpl` 将订单写入 Outbox，`SeckillOrderListener` 异步落库，对账任务补偿异常状态。 |

## 启用边界

Canal 和 ShardingSphere 都默认关闭，避免本地单库启动依赖额外基础设施。开启方式与所需环境变量见项目根目录的 `README.md`。Canal 事件先写 Outbox 再由调度器投递 Kafka，因此 Kafka 短暂不可用不会丢失已处理的 Binlog 通知。
