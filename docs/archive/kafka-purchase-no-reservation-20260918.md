> 历史版本存档，不代表当前实现。当前版本见 [Redis 预占链路](../redis-reservation-chain.md)。

# 优惠券抢购：Kafka 受理、事务建单与故障恢复

本页描述 2026-09-18 时的实现。Redis 只负责活动过滤与令牌桶限流，不预扣库存；Kafka 保存待处理请求；MySQL 保存请求终态、真实库存、订单及生命周期事件。支付与退款沿用可开关的模拟网关，未接入真实支付渠道。

## 一条完整链路

```mermaid
flowchart TD
    A[商家授权并发布秒杀券] --> B[Redis 活动元数据按需加载]
    B --> C[用户提交稳定的 Idempotency-Key]
    C --> D[登录校验、限流、队列健康检查]
    D --> E[Kafka 保存请求并返回生产确认]
    E --> F[接口返回 ACCEPTED，前端查询结果]
    E --> G[消费者读取请求]
    G --> H[MySQL 同事务处理请求、库存、订单和 Outbox]
    H --> I[提交后确认 Kafka offset]
    H --> J[待支付订单]
    J --> K[支付成功、优惠券可用、商家核销]
    J --> L[超时关闭并归还库存]
    H --> M[Outbox 独立投递 Kafka 事件和 Redis 快照]
    G --> N[失败重试、DLT 持久化、授权重放]
```

### 1. 活动发布

商家必须拥有店铺管理权限。发布时保存价格、库存、活动时间、使用期限等规则，首次准入请求遇到缓存未命中时合并回源加载 Redis 元数据；当前没有独立的活动前定时预热任务。金额和使用规则在建单时从服务端数据生成快照。一个用户同一券批次最多创建一张历史订单；关闭后不会恢复该用户的购买资格，其他用户可以购买归还的库存。

### 2. 请求准入

客户端生成标准 UUID，放入 `Idempotency-Key`，同一次购买尝试在网络重试时复用。请求身份按登录用户隔离。同一用户不能把已有请求号用于另一张券。

入口先在有界并发保护下按主键读取已经提交的请求结果，因此旧结果查询/重试不依赖 Redis、Kafka 正常。对于新请求，执行 Redis Lua 活动过滤与令牌桶限流；冷元数据按券合并查询。这里没有 Redis 预占和临时购买资格。

健康检查通过 Kafka Admin 获取 Topic 配置、ISR、起止位点和消费组位点。副本不满足要求、Topic 清理策略不匹配、受理日志存在已知位点缺口、检查过期或积压达到阈值时停止新受理。HTTP 超时不会提前释放尚未结束的生产者发送名额。

已经购买过的用户使用新请求号时仍经过 Kafka，由消费者将新请求关联到已有订单。这避免“返回了已有订单，但这个请求号永远查不到结果”的问题。

### 3. Kafka 可靠受理

请求 Topic 为 `coupon.purchase.request.v1`，Key 为 `userId:voucherId`，固定消费组为 `coupon-order-create-v1`。消息是普通 JSON 字符串，不依赖 Java 类型头或任意类型反序列化。

消息包含版本、UUID 请求号、用户、券批次、服务端准入时间。业务应用是请求 Topic 的唯一可信写入者，部署时必须通过 Kafka ACL 限制生产权限，不能允许浏览器或其他不可信调用方直接提交准入时间。

生产者强制 `acks=all`、`enable.idempotence=true`、有界发送等待，并允许协议层重试。只有收到 Kafka 发送成功结果才返回 `ACCEPTED`。发送超时/中断返回 `UNKNOWN`，不会进行任何库存补偿；明确发生于发送之前的依赖故障返回暂不可用。

Kafka 确认并不代表订单已创建，也不是所有副本每次都同步 fsync 的承诺。消息可靠性受副本、磁盘、保留期及故障切换目标约束。

### 4. MySQL 建单事务

`PurchaseProcessor` 使用独立 READ COMMITTED 短事务：

1. 创建或锁定 `(user_id,request_id)` 请求记录，验证券身份没有改变。
2. 已有终态则返回原结果；已有用户/券订单则关联已有订单。
3. 按消息准入时间复核活动时间，超过最大排队时限则保存 `REJECTED / QUEUE_EXPIRED`。支付倒计时从创建订单开始。
4. 插入最小订单，利用 `UNIQUE(user_id,voucher_id)` 提前检测重复购买。
5. 条件扣库存并递增库存版本。库存不足时删除本事务刚插入、尚未提交的订单占位，保存明确拒绝终态。
6. 成功分支写入 `ORDER_CREATED` Outbox 和请求成功结果，然后一起提交。

库存不足是正常业务拒绝，不进入 DLT。任何数据库技术异常都回滚整个事务；已确认的业务唯一键竞争、锁冲突最多立即重试一次新事务，之后由 Kafka 错误处理器恢复。不把无关订单主键冲突冒充成功。

Redis 入口检查不是最终一人一单约束。Kafka 消息可能在数据库提交后重复投递，且不会重新经过 Redis；请求唯一键防同次尝试重放，订单业务唯一键防不同请求号重复购买，条件扣库存防超卖。

### 5. offset 与重试

专用消费者工厂关闭自动提交，使用 `MANUAL_IMMEDIATE`、同步确认，分区内顺序调用事务服务。事务服务返回后才确认 offset，不把任务丢给无序线程池后提前确认。

失败消息默认短退避重试 3 次，再转投 `coupon.purchase.request.v1.dlt`。转投必须等待 Kafka 确认，失败时抛异常保留原消费位点；转投成功但源位点提交失败，只会产生可幂等处理的重复。

未初始化的消费组只有在分区日志起点为 0 时才从 0 开始。已有位点落后于日志起点、或无位点而历史日志已被裁剪时，停止并要求运维处理，不自动跳到 latest。

### 6. DLT 恢复

DLT 消费者不解析业务后就丢弃，而是先把原始 JSON、原 Topic/分区/offset、异常类型保存到 `coupon_purchase_failure`，再确认 DLT 位点。数据库不可用时持续退避保留 DLT 消息。非法 JSON 也能存档。

尚无终态且存在未重放的失败记录，请求查询返回 `REVIEW`，不伪造 `REJECTED`。所属店铺 OWNER 可以查询并重放可识别的本店请求；不能重放其他商家的记录。重放保留原请求号和准入时间，需先修复根因。重放过了排队期限的请求会得到明确拒绝结果，不会无限保留建单资格。

无法识别用户/券的原始消息只供运维审计，不暴露给商家。保留原 DLT 位点，修复消费者后由运维审查原始消息；不要随意改用户、金额、活动时间或请求号后重新提交。

### 7. 客户端与订单生命周期

两套页面均区分 `ACCEPTED / UNKNOWN / REVIEW / SUCCEEDED / REJECTED`。接受回执不展示为建单成功；最多自动查询 15 次，之后保留请求号供手动查询。同一浏览器不重复并发发送同一次请求，离开页面停止轮询。明确拒绝后，用户再次点击才生成新的尝试编号。

请求结果属于当前用户。跨设备或浏览器会话丢失时仍可按券查询已有订单。`SUCCEEDED` 仅表示订单已经成立，其支付状态从 `/orders` 查询。

支付、关单和核销沿用同一订单状态机：`UNPAID → PAID → USED` 或 `UNPAID → CLOSED`。关闭与归还数据库库存同事务完成。迟到支付进入持久化退款任务；退款使用固定编号，ACK 丢失后重试不会重复退款。支付回调需要签名、流水和金额核验，支付核验任务处理回调丢失。核销校验所属店铺和有效期，状态与核销记录、事件同事务提交。

Outbox 为 Kafka 发布和 Redis 同步分别保存租约、重试时间与确认状态；旧租约回调不能覆盖新租约。Redis 从数据库加载当前完整库存快照，按版本写入，不依据重复消息裸增减库存。

## 接口

| 接口 | 行为 |
|---|---|
| POST `/seckill/{voucherId}/requests` | 带必需的 `Idempotency-Key` 提交异步抢购 |
| POST `/voucher-order/seckill/{id}` | 原地址，已切换到相同异步协议；同样需要请求标识 |
| GET `/seckill/requests/{requestId}` | 当前用户的请求结果；未查到返回 UNKNOWN |
| GET `/voucher-order/seckill/{id}/result` | 按当前用户与券恢复已有订单 |
| GET `/orders/{id}` | 查询本人订单及支付状态 |
| POST `/orders/{id}/payment` | 创建/复用支付流水 |
| POST `/payments/{paymentNo}/simulate` | 仅启用模拟网关时可用 |
| POST `/orders/{id}/close` | 关闭本人未支付订单 |
| POST `/merchant/shops/{shopId}/redemptions` | 商家核销 |
| GET `/merchant/shops/{shopId}/purchase-failures` | OWNER 查看本店异常请求 |
| POST `/merchant/shops/{shopId}/purchase-failures/{id}/replay` | OWNER 授权重放，仍需等待请求结果 |

响应保持现有 `Result` 包装；`success=true` 表示这次接口调用正常，不能用它代替 `data.status` 判断是否生成订单。`ACCEPTED` 和 `UNKNOWN` 均无订单号，必须查询到 `SUCCEEDED` 后再进入支付。

## 故障与兜底

| 故障 | 处理与依据 |
|---|---|
| Redis 宕机 | 停止新请求准入；Kafka 中的旧请求继续处理，数据库库存未被 Redis 预占 |
| 发送前应用退出 | 未确认受理，无库存变更，复用请求号重试 |
| Kafka 已接收但 HTTP 响应丢失 | 查询或重发原请求，数据库结果账本幂等 |
| 消费者退出 | 未提交的消费位点再次投递；事务未提交则回滚，已提交则返回原结果 |
| 同用户多个请求并发 | 订单联合唯一键和整笔事务回滚保证只扣一次库存 |
| 无关主键冲突、格式错误 | 保留 DLT 与故障详情，不能冒充成功 |
| 数据库或 Kafka 长时间不可用 | 积压、拒绝新受理、退避和告警；不能丢弃未完成任务 |
| DLT 发布失败 | 原消费位点不作为已恢复提交 |
| 已有消费位点被 retention 清理 | 停止消费/受理并告警，审计备份或其他日志；不可凭空恢复已丢记录 |
| 缓存/事件发布失败 | 订单不回滚，Outbox 保留独立恢复任务 |
| 支付回调丢失/重复 | 网关核验与流水幂等 |
| 支付与关闭竞争 | 同一订单状态锁定；迟到支付执行幂等退款 |
| 核销重试 | 一次状态迁移和一条核销记录 |

## 安装与切换

没有修改日常运行的数据库。已有环境需维护者在停流后执行迁移：

1. 排空旧预扣协议任务和消息，停止所有旧写入实例；不要混跑新旧订单入口。
2. 确保此前的订单 Outbox 与交易生命周期结构已安装。
3. 执行 `src/main/resources/db/patches/2026-09-18-kafka-purchase.sql`。补丁只增加两张表，不删历史订单；可重复执行。
4. 部署后端和两套前端。启动检查会拒绝缺失的新表或关键约束。
5. 确认 Kafka Topic、消费组、队列健康指标和端到端演示正常后开放流量。

新建库使用完整 `db/hmdp.sql` 即已包含新结构；全量初始化脚本包含原有 DROP TABLE，不得用于已有业务库升级。

本地开发默认单 Broker（replicas=1、min ISR=1）。生产至少应按故障目标配置例如：

```bash
export HMDP_PURCHASE_REPLICAS=3
export HMDP_PURCHASE_MIN_ISR=2
export HMDP_SECKILL_KAFKA_REPLICAS=3
export HMDP_PURCHASE_MAX_LAG=10000
export HMDP_PURCHASE_MAX_QUEUE_SECONDS=300
```

数值是配置示例，不是已验证生产容量。Topic 已存在时，需要运维实际调整副本和配置，修改环境变量不会自动完成副本迁移；健康检查会拒绝不满足配置的请求 Topic。不要在活动中随意改 Key 路由策略。限购唯一键、订单、库存、请求结果及 Outbox 必须处于能共同保证约束的同一数据库事务资源。

## 观测与验证

指标包含 `hmdp.purchase.kafka.ready`、`hmdp.purchase.kafka.lag`、`hmdp.purchase.processed{status}`、`hmdp.purchase.queue.age.ms`、`hmdp.purchase.quarantined`，以及现有 Outbox、支付和退款指标。对未解决 DLT、过期健康检查、接近 retention 的积压、请求完成延迟和磁盘空间配置告警。幂等记录与 DLT 账本至少保留到最大重放/审计窗口结束。

```bash
bash scripts/test-seckill.sh
```

脚本使用独立临时 MySQL、Redis、Kafka 目录与端口，不复用或停止日常服务。覆盖真实 Kafka 接收、停止消费者后恢复、无 Redis 预扣、80 个购买任务竞争 10 份库存、相同/不同请求号并发、事务内故障回滚、确认丢失重放、业务拒绝终态、跨用户结果隔离、非法 JSON 的 DLT 保存、原订单主键冲突后的授权重放、支付关闭竞争和核销等。

演示脚本 `scripts/demo-coupon-flow.py` 会轮询到订单成立后再执行模拟支付、核销。Node 检查验证浏览器脚本状态逻辑，不等同于真实浏览器视觉验收。测试数字是正确性与恢复验证，不能写成 QPS/TPS；多 Broker 故障切换和真实支付渠道需要在对应环境另行验收。

详细执行记录见 `kafka-purchase-validation.md`。
