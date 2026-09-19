> 历史协议文档。当前 HTTP 抢购入口使用 Kafka 先受理、MySQL 异步建单；实现、接口与迁移以 [Kafka 抢购链路](kafka-purchase-chain.md) 为准。

# 历史协议：合并任务表与恢复流程

> 本页保留为旧版本迁移参考。当前运行代码已切换到[数据库原子下单与可靠事件](seckill-confirmed-order.md)，下述旧消费者、worker 和预占脚本已退出主链路。不要按本页配置新版本任务。

本设计保留 Redis 前置预占，把请求、创建消息、Redis 收尾意图合并到 `seckill_order_task`。正式订单、库存、任务位于同一 MySQL 8.0+ / InnoDB 事务资源（使用 FOR SHARE / FOR UPDATE）；Kafka 允许重复投递。数据库是业务终态依据。

```mermaid
flowchart TD
  A[相同购买尝试复用 Idempotency-Key] --> B[Lua 预扣库存与登记 RESERVED]
  B --> C[任务表 ACCEPTED / READY / WAIT_RESULT]
  C --> D[提交后唤醒与定时补扫]
  D --> E[领取消息并发送 Kafka]
  E --> F[消费者锁定任务]
  F --> G[事务扣库存、插订单、SUCCEEDED / PENDING]
  F --> H[业务拒绝：CANCELLED / PENDING]
  I[用户取消或业务期限到达] --> H
  G --> J[Lua 确认预占，库存不变]
  H --> K[Lua 幂等释放预占]
  J --> L[数据库同步状态 DONE]
  K --> L
  M[孤立预占核验] --> H
```

## 状态与完整流程

1. 客户端为一次购买生成 UUID `Idempotency-Key`，重试复用。服务端按用户、券、幂等键生成稳定订单标识，并核验标识归属；先查询已有任务，避免重试重新预扣。
2. Lua 校验活动、版本、订单幂等、用户资格和库存，原子扣库存、写 `RESERVED` 凭证和到期检查 ZSET。活跃凭证不设置 TTL。
3. 数据库在活动版本共享锁内插入任务：`ACCEPTED / READY / WAIT_RESULT`。只在提交确认后返回已受理。调用超时保留预占，不直接退库存。
4. 提交后唤醒 Dispatcher；250ms 补扫兜底。条件领取、唯一租约 token、到期重领、异步 Kafka 回调更新投递字段；失败退避重试，不以投递失败决定业务取消。
5. 消费者事务先锁活动，再锁任务。终态直接幂等返回；有效请求条件扣库存、插订单、写 `SUCCEEDED / PENDING`，共同提交。库存不足/重复购买/过期写 `CANCELLED / PENDING`。异常和唯一键竞争使整笔事务回滚，再次核验。
6. 用户取消和超时取消使用相同锁序，只允许 `ACCEPTED -> CANCELLED`，因此成功与取消不能同时生效。取消接口校验登录用户归属；重复取消返回原结果；已经成功的请求不能再取消。
7. 收尾 worker 从数据库领取终态且待同步的任务。先核对数据库实际订单与终态是否冲突，冲突时记录错误并延后，禁止退款。成功执行 `RESERVED -> CONFIRMED`，库存不变；取消执行 `RESERVED -> RELEASED` 并加一。释放以订单凭证判断是否扣过，以 userId→orderId 比较决定是否删除资格；如果用户已有另一笔有效订单，同一 Lua 恢复那笔订单的资格映射。确认 Lua 完成后才写 `DONE`；响应丢失可重试。
8. 对账按下一次执行时间分页：重放卡住任务、事务取消过期任务、重试收尾；逐条隔离异常。Redis 孤立预占先插入取消任务，再收尾；并发迟到受理由同一订单唯一键阻止。
9. Redis 已确认的凭证/库存缺失或损坏进入受控重建：数据库活动设为 `REBUILDING` 并增加 epoch（围栏）；独占活动锁阻止新受理/消费，关闭已有未终态请求，按数据库库存及已购订单构建新 epoch，最后开放。旧 Lua 必须验证当前 epoch，不能修改新库存。重建失败保留关闭状态，恢复后重试。连接异常、读取超时只表示结果未知，不直接触发重建或取消原订单；`ready.lua` 单独返回确定的数据健康结果，网络异常向外传播并重试。

## 字段含义

- `biz_status`: ACCEPTED（已受理）、SUCCEEDED（订单事务已提交）、CANCELLED（创建请求关闭）。终态不可互转。
- `send_status`: READY、SENDING、SENT、RETRY、NOT_REQUIRED。SENT 不是下单成功。
- `redis_sync_status`: WAIT_RESULT（等待业务终态）、PENDING（待确认/释放）、DONE（收尾完成或已被新版本重建覆盖）。
- `epoch`: 库存代际版本；与领取任务的随机 token 是不同概念。

## 故障处理

| 故障 | 恢复依据与处理 |
| --- | --- |
| Lua 超时或预扣后宕机 | 相同标识核验；孤立凭证先持久化取消再释放 |
| 数据库提交结果未知 | 主库幂等查询/重试，不根据网络异常退库存 |
| Kafka 不可用、发送 ACK 丢失 | 持久化任务重发；消费按任务幂等 |
| 库存扣减后插入订单失败 | 库存、订单、业务状态整个事务回滚 |
| 数据库提交后消费 ACK 丢失 | 重投读到终态，不重复扣减 |
| Redis 收尾成功后数据库确认失败 | 凭证状态保证 Lua 重试不重复加库存 |
| 取消和消费并发 | 活动锁→任务锁统一顺序、同一事务决定终态 |
| Redis 临时断连 | 保持当前活动版本和已受理任务，连接恢复后继续处理；业务期限仍按配置执行 |
| 重复预约覆盖原已购资格 | 释放当前凭证时原子恢复数据库实际成功订单的资格，不依赖人工提前修复 |
| CANCELLED 任务却已有同号订单 | 收尾拒绝释放，持久化错误并核验，不猜测业务结果 |
| Redis 故障切换或凭证丢失 | 冻结该券并重建，不盲目 INCR 或覆盖在线库存 |
| 对账 worker 宕机 | DB 到期时间与租约、Redis ZSET 保留待办 |

## 约束与运维

本方案承诺已确认受理的请求最终成功或取消，不承诺每个受理请求都成功；要求 MySQL 已提交依据可恢复、依赖最终恢复、后台 worker 持续执行。任务和终态预占默认不自动删除；归档必须保留幂等与重放边界。

Redis 重建短暂关闭单券，可能取消尚未完成的请求；这是恢复策略，不是支付后退款。首次初始化也使用同一流程。新链路使用独立 Kafka topic，升级前必须停止旧入口、排空旧 Outbox/pending/消费，再切换；不允许两种协议同时修改同一业务库存。迁移 SQL 需先在目标库执行，不能直接在未迁移库启动新入口。

幂等主库查询增加一次索引读取；250ms/批大小是压测起点，关注最老待发年龄、任务终态 P99、DB 锁等待、Kafka lag 和 Redis 收尾积压。库存重建与受理事务通过数据库活动行协调，禁止其他写路径绕过围栏。

## 实现入口

核心代码位于 `com.hmdp.seckill`：

- `SeckillOrderApplication`：幂等受理、结果未知语义和主库状态查询。
- `SeckillTaskFlow`：成功、取消、孤立预占关闭的事务边界。
- `SeckillTaskRepository`：任务、库存围栏、租约条件更新和分页扫描。
- `SeckillReservations` 与 `lua/seckill-task/`：Redis 预占、确认、释放、空闲库存核验与新版本发布。
- `SeckillInventoryLifecycle`：先持久化新版本围栏，再独占活动锁重建；每次尝试都分配新 epoch，包括重建中途失败后的重试。
- `SeckillTaskWorker`：即时唤醒、投递/收尾/对账三类工作；独立调度池、有界在途消息、逐条错误隔离。
- `SeckillKafkaConfiguration`：自动提交关闭、RECORD ack，事务返回后提交消费进度；DLT 处理失败等待恢复，不循环投递回 DLT。

## 接口与配置

`POST /voucher-order/seckill/{voucherId}` 支持 `Idempotency-Key: 标准UUID`。前端保存幂等键直到请求确定取消；网络超时不能换键。缺省键仅为旧客户端兼容，新客户端必须携带。成功受理返回字符串形式订单号，避免 JavaScript 丢失 63 位整数精度；不能据此显示订单创建成功。

`GET /voucher-order/status/{orderId}` 从主库返回 ACCEPTED / SUCCEEDED / CANCELLED。数据库提交未知时 POST 的失败信封携带 UNKNOWN 和订单号；原键重试能找回已提交任务。业务取消与 Redis 是否已经释放通过描述区分。

`POST /voucher-order/{orderId}/cancel` 取消当前登录用户尚未创建成功的请求，不需要生成新幂等键。成功返回状态 DTO；刚提交取消时可能仍显示“预占正在释放”。重复取消幂等成功；他人或不存在的任务返回“订单不存在”；已经创建成功的任务返回失败信封和 SUCCEEDED 状态，原订单保持有效。取消调用超时返回 UNKNOWN，客户端继续查询或使用原订单号重试取消，不直接重新抢购。

默认：发布 250ms、收尾 500ms、对账 5s；请求处理期限 120s、孤立预占核验门槛 30s、业务重查 15s；批大小 100、每轮发布最多 4 批、最多 400 个在途发送。配置位于 `hmdp.seckill.task`。这些是功能默认值，不是压测后的容量承诺。

## 升级步骤

1. 关闭旧秒杀受理入口，让旧 `seckill.order` 消费者、Outbox 和旧对账处理完存量；人工核验 DEAD、无结果 SENT 和残留 PENDING，不允许仅删除 Redis 凭证来排空。
2. 停止旧版本消费/补偿实例。在业务库执行 `src/main/resources/db/patches/2026-09-10-seckill-order-task.sql`；确认既有订单唯一索引。
3. 发布新版本，使用独立 topic `seckill.order.task.v1` 和 `seckill.order.task.v1.dlt`。新旧消费者不能同时扣数据库库存。通用 Outbox 继续用于博客/数据库变更。
4. 首次请求通过数据库围栏初始化 Redis 新命名空间；检查请求最终落库、Redis 确认和接口返回，再开放活动流量。
5. 如果关闭本地调度，在 XXL-JOB 配置 `seckillTaskPublishJob`、`seckillTaskSyncJob`、`seckillTaskReconcileJob` 三个 Handler。部署级 Kafka 副本、min ISR 和持久化需按环境配置；topic 默认单副本仅用于本地开发。

任务、终态凭证和历史 epoch 默认保留，未提供自动删除策略。长期部署需要定义归档、内存预算及历史版本清理流程；清理不能允许旧请求重新预占，也不能重新应用已被库存基线覆盖的旧补偿。库存重建按券在独占事务内读取订单并写 Redis，适用于当前规模；大规模活动应改为分批构建、最后发布版本，保持同样围栏语义。

## 验证与监控

`mvn test` 执行单元和装配测试。`bash scripts/test-seckill.sh` 自动启动独立临时 MySQL、Redis、Kafka（需要本机命令行程序、Java 21、支持 standalone KRaft 的 Kafka），运行测试后关闭自己创建的进程，日志保留在临时目录；端口被占用时拒绝复用或停止既有服务。

真实基础设施测试通过 `-Dseckill.it=true` 开启，使用专用 MySQL 13388 / Redis 16388；加 `-Dseckill.kafka.it=true` 验证 Kafka 19092 的真实投递、反序列化和重复消费。测试不加载业务 dev 配置、不访问 3306/6379/9092。不要把集成测试端口连接到业务数据。

故障测试覆盖：提交结果未知、孤立预占与迟到受理、事务插单后异常回滚、联合唯一键竞争、消费与取消竞争、发送租约过期、旧回调、DLT、重复确认/释放、Redis 凭证丢失、错误类型、重建失败恢复、失败重建不复用 epoch、旧信号不关闭新版本、单条异常不阻塞后续任务。

应用计数器为 `hmdp.seckill.task.actions{action=...}`。运维还应检查下列数据库积压，结合 Kafka lag 与订单终态 P95/P99 判断调度参数：

```sql
SELECT biz_status, send_status, redis_sync_status, COUNT(*) AS tasks,
       MIN(created_at) AS oldest_created, MIN(deadline) AS earliest_deadline
FROM seckill_order_task
WHERE biz_status='ACCEPTED' OR redis_sync_status='PENDING'
GROUP BY biz_status, send_status, redis_sync_status;

SELECT voucher_id, epoch, mode, reason, updated_at
FROM seckill_inventory WHERE mode<>'OPEN';
```

对账默认自动修复空闲时可安全核对的库存/资格差异；有在途预占时不直接覆盖库存。人工排查不能绕过事务状态机直接 INCR。客户端网络错误、Kafka DLT、发送失败都不等于下单已经取消。

## 本次验证结果（2026-09-10）

已实际执行 `bash scripts/test-seckill.sh`：94 项测试通过，失败 0、错误 0、跳过 0；其中 `SeckillTaskIntegrationTest` 为 32 项真实 MySQL/Redis 集成测试，包含真实 Kafka 投递、反序列化、重复消费。覆盖用户取消权限、重复取消、原请求取消后新请求购买、用户取消与成功提交并发、Redis 连接异常不误重建、重复预约资格自动恢复、错误取消记录禁止退款、迟到释放不删除新预约。另有 Spring 组件装配验证。

隔离测试进程已关闭；该次隔离测试未修改业务数据库。尚未进行高并发容量压测、真实集群主从切换/掉电测试，不能将功能故障注入结果解释为生产吞吐量或任意数据丢失条件下的保证。前端已将“已受理”与“订单已创建”分开，并按登录账户保存重试键和订单号。

2026-09-11 本地运行排障时，确认 `127.0.0.1:3306/hmdp` 缺少两张新任务表，已执行现有迁移补丁创建 `seckill_order_task` 和 `seckill_inventory`。既有订单表的 `uk_user_voucher(user_id, voucher_id)` 已存在，未修改原订单数据。其他环境仍需分别执行迁移。
