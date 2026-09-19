# Redis 预占 → Kafka 异步建单 → MySQL Outbox：当前实现

本文件描述 2026-09-19 的实际实现，替代此前“不预扣 Redis 库存”的讨论与实现说明。交易支付仍为可开关的模拟网关，不产生真实资金流。

## 业务规则与成功语义

一个用户在同一券批次最多持有一份未支付、已支付或已核销订单；未支付订单关闭后可再次抢购，历史订单保留。重新购买必须生成新的 UUID 请求标识。同一用户的同一请求 ID 永远返回原处理结果，即使对应订单后来关闭。

- `UNKNOWN`：结果尚未确认，保留原请求 ID 查询/重试；不能当作失败释放库存。
- `ACCEPTED`：Kafka 已确认接收；不代表正式订单已创建。
- `SUCCEEDED`：MySQL 建单事务已经提交，返回字符串订单 ID。
- `REJECTED`：MySQL 已保存终止决定，之后迟到消息不能再创建该请求的订单。
- `REVIEW`：消息进入 DLT 并保存到审计表，等待修复；不是自动取消。

Redis Lua 成功本身不作“订单已抢到”的承诺。Redis 在 Kafka 确认前丢掉尚无其他持久化副本的记录时，不能保证还原原占用。Kafka 接收后若库存恢复切换活动版本，尚未建单的旧请求会明确终止，已建订单保留。

## 正常链路及每一步的数据变化

以总库存 10、用户 U、请求 R 为例：

| 阶段 | Redis | MySQL | Kafka |
|---|---|---|---|
| 初始化 | 新版本库存 10；恢复有效购买资格 | 活动版本 READY，库存 10 | 无 |
| Lua 预占 | 库存 9；用户 U→R；R=RESERVED；写发送/结果核对索引 | 库存仍为 10 | 无 |
| 发送得到 ACK | R 的 sendStatus=SENT；删除待发送项 | 未必已经建单 | 保存 schemaVersion=2 的请求 |
| 消费事务提交 | 可能仍为 RESERVED，库存仍为 9 | 请求 SUCCEEDED、正式订单、库存 9、ORDER_CREATED Outbox 一起提交 | 提交消费位点 |
| Outbox 回写 | R=CONFIRMED，记录订单 ID/版本；库存不再扣减；删除核对项 | cache_done_at 标记完成 | 生命周期事件单独投递/重试 |
| 用户关闭待支付订单 | 暂时仍为 9 | 订单 CLOSED、库存 10、有效购买资格释放、ORDER_CLOSED Outbox 同事务提交 | 原请求消息不改变 |
| 关闭事件回写 | R=RELEASED，库存 10；只移除仍属于 R 的用户映射 | 缓存目的地确认 | 生命周期事件仍独立处理 |

Redis 和 MySQL 的“可用库存”在有预占未落库、关闭未回写时不相等。券列表显示的是数据库缓存快照，不参与抢购库存判定。禁止定时将 MySQL stock 直接覆盖到正在售卖的 Redis 预占库存。

入口 `PurchaseApplication`：有界并发 → 请求终态查询 → Kafka 健康/积压闸门 → 准备活动 → Lua 预占 → 立即尝试发送。发送许可由 `ReservationWorker` 持有到 producer future 完成，HTTP 等待超时不能解除真实发送并发上限。

消费者 `PurchaseProcessor`：活动行锁/版本校验 → 请求行幂等锁 → 有效订单校验 → 时间与资格校验 → 插入订单 → `stock>0` 条件扣减 → 订单 Outbox → 请求结果 → 一起提交。死锁等锁异常在整个事务回滚后有限重试；其他异常交给 Kafka 重试/DLT。Kafka offset 在事务返回后确认。

订单表用生成列 `active_user_id = CASE WHEN status <> 4 THEN user_id ELSE NULL END` 和唯一键 `(active_user_id,voucher_id)` 实现有效订单唯一约束；这与单独的资格占用表等价地表达本项目的业务规则，但减少了一个需要同步维护的状态。关闭订单会在同一事务内使生成列变为 NULL。请求表的 `(user_id,request_id)` 唯一键负责消息幂等，两个约束解决不同问题。

## Redis 数据结构

同一券批次使用 `{voucherId}` hash tag，脚本涉及的所有 key 均明确通过 KEYS 传入。当前运行和故障验证针对单节点 Redis；不能把 hash tag 兼容性当成已经验证 Redis Cluster。

| Key 后缀（前缀 `seckill:reservation:{voucherId}:`） | 类型 | 含义 |
|---|---|---|
| metadata | Hash | epoch、state、begin、end、total、Redis runId |
| g:epoch:stock | String | 当前版本可分配库存 |
| g:epoch:users | Hash | userId → requestId；有效购买资格 |
| g:epoch:hold:userId:requestId | Hash | 用户/请求/版本/受理时间/状态/订单/发送 token |
| g:epoch:send | ZSet | 待发送任务；score 为下次可领取时间 |
| g:epoch:resolve | ZSet | 待核对请求；score 为最长等待截止时间 |

预占 Lua 同时完成校验、扣减和写日志/索引。运行时错误不会自动回滚脚本已完成的写入，因此先检查 key 类型、数值和库存守恒，再执行写入。释放 Lua 同样预校验，避免先 INCR 后发生 WRONGTYPE 导致重试重复加库存。大订单 ID 全程使用字符串。

占用中的 key 不设置 TTL；名额过期必须通过 MySQL 持久化终止决定后释放。当前保留终态 Hash 和旧版本 key 供故障审计，没有在线自动归档器；长期运行需要监控内存并在确认版本已退出、记录完成归档后清理，不能开启任意淘汰占用记录的策略。

## 发送与结果补偿

`ReservationWorker` 按 MySQL 活动 ID 游标分页，读取各活动的到期 ZSet；不使用 Redis KEYS 或遍历全部订单。每批最多 32 个活动、每活动最多 32 个待发送/待核对项。默认扫描间隔 100ms，活动多或存在积压时不保证每项在 100ms 内被扫描。

发送任务先 Lua 领取租约，保存随机 token，并将 score 延后 15 秒。Kafka ACK 后，只有当前 token 能标记 SENT/移除索引。发送失败或进程崩溃不会删除占用；租约过期可补发同一请求。ACK 丢失会导致重复消息，消费者请求幂等消除重复业务效果。

结果核对默认在 300 秒后执行。任务使用数据库时间再次判断是否确实到期，通过新的 MySQL 事务锁定请求并保存 `QUEUE_EXPIRED` 和释放 Outbox。已经成功的请求直接同步正式订单状态。已经终止的请求保持原结果，并确保当前占用版本有释放任务。同一个请求 ID 若跨库存恢复版本发生竞态，释放任务按 `(user,request,voucher,epoch)` 去重。

释放任务表 `coupon_reservation_outbox` 用于没有正式订单的拒绝/取消；已有正式订单的生命周期仍用 `seckill_order_outbox`。前者可由多个扫描器读取，活动行锁及 Redis 状态 CAS 保证重复执行不重复加库存。后者使用已有的投递租约/token。两个目的地（Redis、生命周期 Kafka）独立确认，不相互冒充成功。

## 故障与处理

| 故障 | 实际处理 | 不能做的操作 |
|---|---|---|
| Lua 成功、应用在发送前退出 | Redis 待发送索引扫描补发 | 只存进程内队列 |
| Kafka 已保存但 ACK 丢失 | 同 ID 重发，数据库幂等 | 换 ID 重发、直接释放 |
| MySQL 临时异常/事务回滚 | 保留 Redis 预占，重试或 DLT | 给 MySQL 再加库存 |
| MySQL 已提交但连接/ACK 丢失 | 同请求查询/重放返回已提交结果 | 看到异常就认定没建单 |
| 事务回滚后决定终止 | 新事务写终止结果与释放任务 | 依赖已回滚事务里的 Outbox |
| Redis 放行但 MySQL 无库存 | 持久化拒绝并暂停该活动；恢复前核对权威库存 | 将虚假名额放回继续售卖 |
| Redis 回写失败 | Outbox 保留、重试；订单不回滚 | 二次扣减 Redis 库存 |
| Redis 已释放但任务确认失败 | 再次执行看到 RELEASED，不再 INCR | 按重试次数加库存 |
| 用户取消与建单竞争 | 通过活动/请求锁串行决定一个结果 | 先 Redis 释放再决定是否取消 |
| 订单关闭与支付回调竞争 | 订单行锁与条件状态迁移；关闭后迟到扣款进入持久化退款补偿 | 重新打开已释放库存的旧订单 |
| 消息多次失败 | 可靠投递 DLT，再提交源位点；DLT 消费先存审计表 | 因 DLT 就自动认定业务失败 |
| Redis key 缺失/结构损坏 | 拒绝分配或回写；暂停/人工恢复 | 猜测库存或盲目 INCR |

## Redis 重启与活动恢复

`healthy` 检查活动版本、READY、库存 key 和 Redis `INFO server` 的 run_id。重启/切换实例即便恢复了旧 key，也需要显式重建；Redis ACL 必须允许读取 INFO server。入口检查与网络故障之间仍存在时间窗口，MySQL 最终条件扣减/唯一约束始终保留。不能声称 Redis、Kafka、MySQL 有跨系统原子事务。

恢复 API 仅店铺 OWNER 可用：

```text
POST /merchant/shops/{shopId}/vouchers/{voucherId}/reservation-recovery
Authorization: Bearer <owner token>
```

步骤：

1. 锁定 MySQL 活动行，持久化分配新 epoch 和 RECOVERING，先提交。失败的重建也不能复用旧 epoch。
2. 再次锁定活动行，验证版本归属，暂停 Redis 入口。建单与库存归还都经过该活动锁，防止快照与库存变更交叉。
3. 核对 `MySQL 可用库存 + 非关闭订单数 = total_stock`；不成立则停在暂停态，不自动“修正”库存事实。
4. 从 MySQL 恢复新版本库存、有效用户资格和已建订单；旧版本尚未建单的消息到达后得到 EPOCH_REPLACED。已成功请求不改变原结果。
5. 保存已关闭事件水位：重建已经包含的库存归还事件不能再次加库存；新版本之后真正发生的关闭仍正常释放。
6. 提交 READY。重建中途失败则暂停，允许负责人再次恢复。旧请求补偿在新版本中按“已被快照覆盖”完成。

此策略优先保全已提交订单与库存安全，不保证故障期间每一个已进入 Kafka 的未建单请求最终成交。Kafka 保留期耗尽或副本整体丢失也不在无限可靠承诺内。

## API、调度与部署

```text
POST /seckill/{voucherId}/requests             Idempotency-Key: UUID
GET  /seckill/requests/{requestId}             当前登录用户查询
POST /seckill/{voucherId}/requests/{requestId}/cancel
POST /orders/{orderId}/close                  已建未支付订单关闭
GET  /merchant/shops/{shopId}/purchase-failures
POST /merchant/shops/{shopId}/purchase-failures/{id}/replay
```

请求取消返回 SUCCEEDED 表示建单先完成，此时通过正式订单关闭接口取消；UNKNOWN 表示暂时没有足够信息确认取消，不能显示“取消成功”。活动恢复是批次级操作，会终止该活动旧版本未建单请求。

Kafka ACL 应只允许受信任的应用生产抢购消息；用户 ID、受理时间与活动版本来自服务端，不允许浏览器直接写 Topic。

Kafka 请求 Topic 为 `coupon.purchase.request.v2`，DLT 为 `.dlt`，消费者组为 `coupon-order-create-v2`。producer 使用 acks=all 和幂等发送；默认本地单副本，不能宣称具备多副本容灾。生产拓扑需按部署配置副本数和 minISR，并验证失去节点后的行为。

已有库：停流，排空并停止所有旧写入者/消费者，处理旧 v1 DLT，按顺序执行尚未安装的 09-12 订单 Outbox、09-12 生命周期、09-18 Kafka 请求、09-19 Redis 预占补丁。09-19 是一次性 ALTER，不可重复执行。新库直接使用 hmdp.sql，不再运行这些增量补丁。不要用全量建库脚本覆盖已有业务数据。

设置 Redis 持久化与备份、内存告警及 noeviction；应用不自动修改已有 Redis 服务器配置。AOF/副本配置决定故障丢失窗口，不能把 Lua 原子性等同于持久化。

默认本地调度自动执行。关闭 `hmdp.scheduler.local-enabled` 时，必须在 XXL-JOB 配置新增 `couponReservationRepairJob`，并保留订单 Outbox、超时关单、支付核对、退款任务。监控 `hmdp.purchase.reservation{outcome=...}`、Kafka lag、两张 Outbox 的待处理数/最老年龄、PAUSED 活动以及 Redis 内存。

## 验证与依据

```bash
bash scripts/test-seckill.sh
```

脚本使用隔离端口及临时数据目录，不修改正常服务的数据。测试覆盖真实 HTTP/Kafka/MySQL/Redis、并发预占、重复消息、回滚、补发、取消竞争、版本恢复、DLT 重放及支付/核销回归。见 [验证记录](redis-reservation-validation.md)。单节点故障注入和 run_id 变化模拟，不等同于已完成 Redis 集群故障转移、磁盘掉电或多 Broker 容灾演练。

原理参考：[Redis Lua](https://redis.io/docs/latest/develop/programmability/eval-intro/)、[Redis 持久化](https://redis.io/docs/latest/operate/oss_and_stack/management/persistence/)、[MySQL 事务错误处理](https://dev.mysql.com/doc/refman/8.4/en/innodb-error-handling.html)、[Transactional Outbox](https://docs.aws.amazon.com/prescriptive-guidance/latest/cloud-design-patterns/transactional-outbox.html)。
