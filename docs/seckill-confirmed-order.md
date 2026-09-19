> 历史协议文档。当前 HTTP 抢购入口使用 Kafka 先受理、MySQL 异步建单；实现、接口与迁移以 [Kafka 抢购链路](kafka-purchase-chain.md) 为准。

# 秒杀：数据库原子下单与可靠事件

当前已扩展为支付、关闭、退款补偿和核销的完整生命周期，完整说明见 [coupon-lifecycle.md](coupon-lifecycle.md)。本页侧重秒杀创建入口。

当前入口使用同步确认协议。订单、数据库库存和 Outbox 在同一个 MySQL / InnoDB 事务提交后，才返回成功。Redis 用于快速过滤和流量准入，Kafka 传递已经成立的订单事件。

## 请求与结果

1. 从登录身份获取 userId；Idempotency-Key 为可选标准 UUID，相同购买尝试复用它。
2. Redis Lua 优先返回已确认订单，快速过滤售罄和活动时间，并按券限制进入数据库的速率。该脚本不预占、不扣库存、不登记临时购买资格。
3. 每个应用实例有界并发准入，超过容量立即返回繁忙，不在连接池前排长队。缓存 MISS 使用短时 Caffeine 合并同券的元数据读取；热缓存拒绝不查询 MySQL。Redis 故障时停止新的下单准入，不放大数据库访问。
4. 在一个 READ COMMITTED、REQUIRES_NEW 的短事务内依次插入最小订单、条件扣库存并增加 stock_version、插入 seckill_order_outbox。任何一步失败都回滚整个事务。事务内无 Redis、Kafka 或 HTTP 调用。
5. 业务唯一键冲突在事务回滚后按 userId + voucherId 查询已存在订单；不相关的订单 ID 冲突不能当作成功。锁冲突最多重试一次完整事务。
6. 成功保持原来的字符串 orderId 响应格式，含义改为“订单已创建”。查询返回 SUCCEEDED；未查到提交结果时返回 UNKNOWN，不据此执行退款或释放资格。

接口：

| 接口 | 含义 |
|---|---|
| POST /voucher-order/seckill/{id} | 同步创建订单；传入 Idempotency-Key 可稳定识别同一尝试 |
| GET /voucher-order/status/{orderId} | 查询自己已提交的订单 |
| GET /voucher-order/seckill/{id}/result | 根据当前用户与券查订单，适用于响应丢失、缓存丢失、其他设备重试 |
| POST /voucher-order/{orderId}/cancel | 兼容旧地址，明确拒绝取消下单请求；不写订单或库存 |

结果查询有独立的用户限流和应用内并发上限。买家缓存缺失且已经售罄时，下单入口可以被快速过滤；客户端必须使用购买结果接口恢复已有订单，不能把这次过滤当成上一次请求失败。前端收到下单错误会主动查询一次购买结果，并保留原请求标识；页面提供“查看购买结果”。

一人一单按同一用户、同一券批次的历史订单限制。已成立未支付订单可通过 `/orders/{id}/close` 关闭，支付与核销见完整链路接口；关闭后保留历史资格，不允许同一用户重新购买。

## 核心不变量

不考虑外部补库存与既有订单退款时：

- stock >= 0。
- 剩余库存 + 已创建订单数 = 初始库存。
- UNIQUE(user_id, voucher_id)，两列 NOT NULL。
- 每个新订单对应且仅对应一条 ORDER_CREATED Outbox 记录。
- 外围故障不会删除已成立订单、增加库存或释放购买资格。

库存、订单、Outbox 必须在同一个物理数据库/事务资源。不得按订单号把同一用户与券的唯一约束拆到不同数据库。库存分桶尚未引入；应先以真实成交吞吐和持锁延迟确认瓶颈。

## Outbox 与缓存恢复

seckill_order_outbox 使用独立 event_id，以及 (order_id,event_version) 唯一约束；同一订单可以产生创建、支付、关闭、核销等多个版本的事件。记录分为 Kafka 和 CACHE 两个投递目的地，各自有 done_at、next_at、随机 lease token、attempts 和 error：

- Kafka 发布到 coupon.order.lifecycle.v1，key 是 orderId，载荷 ID 均为字符串。
- Redis 同步直接从 Outbox 执行，不依赖 Kafka 可用性。更新已经确认的买家映射，并查询当前数据库库存的完整快照。
- 两个目的地独立领取、ACK、指数退避，最长退避默认 30 秒，不在固定次数后丢弃事件。
- 实例崩溃或 ACK 更新失败后，租约到期重新领取。新的随机 token 拒绝旧回调覆盖。
- 提交后异步唤醒只降低延迟；持久化轮询才是恢复依据。任何唤醒或缓存异常都不能改变已经提交的成功结果。

缓存命名空间为 seckill:confirmed:{voucherId}:*，与所有旧 Redis 预占键隔离。元数据 TTL 默认 3 秒，买家映射默认 24 小时。元数据版本以十进制字符串比较，避免 Lua 对 BIGINT 的精度损失；旧版本不能覆盖新版本。事件不执行裸 INCR/DECR。键被删除后从数据库加载；快照 TTL 也限制了在缓存丢失、重建和迟到写入时的误拒绝持续时间。

今后需要修改库存或活动时间时，必须在权威数据库写入中增加 stock_version。若增加订单取消或库存归还，先定义业务状态迁移，并把归还与订单状态更新放进同一事务，不能靠消息执行裸加库存。

Kafka 事件是事实通知，消费者不得重新执行下单。新增下游数据库副作用时，应把 eventId 去重与副作用同事务提交；已发布表示 Kafka 收到消息，不代表所有下游业务已处理。生产 topic 副本、min.insync.replicas、持久化、保留期与下游重放策略应结合故障目标配置。

## 升级步骤

本次修改没有操作运行中的业务库。已有环境按以下顺序切换：

1. 暂停旧下单入口，等待旧请求事务结束。保持旧版本运行，先排空旧 Kafka 消费、旧 Outbox、ACCEPTED 任务及 Redis 待收尾任务；再停止所有旧写入实例。不能直接部署新消费者代替旧消费者排空。
2. 确认三张新核心表使用 InnoDB，订单表存在 UNIQUE(user_id, voucher_id)，两列非空。清理重复历史数据须由维护者明确决定，补丁不会替业务删除订单。
3. 对已有数据库依次执行尚未安装的 src/main/resources/db/patches/2026-09-12-seckill-order-outbox.sql 和 2026-09-12-trade-lifecycle.sql：安装库存版本、生命周期快照和事件、支付退款核销及缓存恢复表。若唯一索引尚未安装，应先处理历史重复并安装原唯一索引补丁。
4. 启动新版本并验证购买结果查询、库存和 Outbox。初始化检查在应用启动阶段验证表结构、唯一约束、存储引擎；若旧 seckill_order_task 仍有 ACCEPTED 或 redis_sync_status=PENDING 则拒绝启动。
5. 停用旧 XXL-JOB 的 seckillTaskPublishJob、seckillTaskSyncJob、seckillTaskReconcileJob、seckillOrderReconciliationJob。需要外部调度时，配置完整链路文档列出的六个任务。
6. 验证完成后开放流量。旧任务表、旧 Redis 键可在确认排空后按保留策略清理；新代码不会自动删除历史数据。

增量补丁中的 ADD COLUMN 只执行一次。新建数据库的 hmdp.sql 已包含新字段和 Outbox，不再重复执行该补丁。hmdp.sql 是全量初始化脚本，不能用于升级已有业务库。

该协议不支持新旧版本同时写入。数据库迁移和切换需要在停流后执行。退回旧写入协议前同样必须停流，并从数据库库存与购买记录重建旧 Redis 状态；不能复用升级前的旧预占库存。

强保证以权威数据库保留已确认提交、单主写入及安全故障切换为前提。不能把允许丢失已提交事务的异步复制切主当成零数据丢失。生产落盘、复制确认与切主策略必须与故障目标匹配。

## 调度与容量

- seckillOrderEventPublishJob：发送 Kafka 事件，本地默认 250ms。
- seckillOrderCacheSyncJob：同步 Redis，本地默认 500ms。
- 关闭 hmdp.scheduler.local-enabled 后，必须配置完整链路文档列出的全部外部任务。即时唤醒不能替代它们。
- hmdp.seckill.order.max-concurrent-orders 默认 8，是单实例正在执行下单的上限；查询单独默认 2。应为共享连接池中的其他业务和 Outbox 留余量。
- admission-rate 默认每券 200 次/秒、admission-burst 默认 40；这是保守初值，不代表项目压测容量。
- max-publish-in-flight 默认 32，控制 Kafka 未完成投递数量。
- Kafka 不可用会积压事件。持续关注未完成事件数、最老记录年龄、错误和磁盘容量；不能通过删除未完成记录消除积压。

指标：hmdp.seckill.order.events，action 包括 published、cache_synced、publish_retry、cache_retry、publish_scan_error、cache_scan_error。

积压查询：

```sql
SELECT COUNT(*) AS pending, MIN(created_at) AS oldest
FROM seckill_order_outbox WHERE publish_done_at IS NULL;
SELECT COUNT(*) AS pending, MIN(created_at) AS oldest
FROM seckill_order_outbox WHERE cache_done_at IS NULL;
```

故障修复后可对指定记录将对应 next_at 设为 NOW(3)，等待自动重试；不要修改订单、库存或伪造 done_at。已经完成且超过事件重放/审计保留期限的 Outbox 可批量归档，不能删除尚未完成任何目的地的记录。

## 验证

```bash
mvn clean test
node scripts/test-seckill-client.cjs
bash scripts/test-seckill.sh
```

默认 Maven 运行单元测试并跳过外部服务集成测试。集成脚本启动独立临时数据目录和端口 13388 / 16388 / 19092 / 19093，运行全部 Java 与客户端测试，结束后停止自己启动的进程并保留日志。它不会复用或停止应用正常端口的服务。

覆盖多用户超库存竞争、同用户不同请求并发、事务内故障回滚、活动时间复核、订单 ID 冲突、提交响应丢失、售罄后结果查询、Redis/Kafka 故障、旧 ACK 隔离、持续重试、缓存丢失与乱序快照、真实 Kafka 事件、迁移前置检查和前端请求标识保留。并发测试用于验证不变量，不是生产容量基准。
