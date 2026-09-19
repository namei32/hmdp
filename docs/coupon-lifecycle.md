> 当前入口包含 Redis 原子预占与 Kafka v2 异步建单；具体库存变化、资格释放、补发和版本恢复以 [当前完整链路](redis-reservation-chain.md) 为准。

# 优惠券从发布到核销：实现与演示

本项目在课程项目基础上完成二次开发，面向 Java 后端实习/校招展示交易设计与故障恢复能力。支付、退款使用独立持久化的模拟网关，不涉及真实资金。

## 一条业务主线

商家授权 → 发布活动 → 用户浏览 → Kafka 确认受理 → 异步创建未支付订单 → 模拟支付 → 到店核销。

请求与订单创建阶段详见 [Kafka 抢购链路](kafka-purchase-chain.md)，客户端必须等待请求结果为 SUCCEEDED 才进入支付。

未支付订单可主动关闭或由超时任务关闭并归还库存。支付和关闭竞争同一订单状态；已关闭订单收到支付成功时，生成退款任务，补偿完成后订单仍然保持 CLOSED。

```mermaid
stateDiagram-v2
    [*] --> UNPAID: 下单事务提交
    UNPAID --> PAID: 支付确认
    UNPAID --> CLOSED: 用户关闭或超时
    PAID --> USED: 所属商家核销
    CLOSED --> CLOSED: 迟到支付退款补偿
```

订单状态与支付状态分别保存。订单使用原有数字 1/2/3/4，API 输出 UNPAID/PAID/USED/CLOSED。支付流水为 PENDING/SUCCEEDED/REFUND_PENDING/REFUNDED。下单入口的 SUCCEEDED 只代表创建成功，生命周期状态以 /orders 接口为准。

## 一致性边界

- 生成列 active_user_id 与 voucher_id 的联合唯一约束限制有效订单；关闭未支付订单后释放资格，用户可以使用新请求 ID 再次抢购，历史订单保留。
- 下单事务写入订单快照、条件扣库存、增加 stock_version、写入 ORDER_CREATED 事件。
- 标题、规则、金额、所属商家及使用期限在下单时由数据库生成快照，不接收客户端金额或身份覆盖。
- 关闭事务只允许 UNPAID → CLOSED，并在同一事务中归还一次库存、写入 ORDER_CLOSED。
- 支付事务只允许未超支付期限的 UNPAID → PAID；网关已扣款但本地已关闭/超时的订单转入退款补偿。
- 核销事务检查店铺归属、订单状态与使用时间，PAID → USED 和唯一核销记录、事件一同提交。
- 支付/核销不再扣库存。已核销和已支付订单不能通过关闭接口回补库存。
- 请求超时不等于交易失败；通过订单详情或按券查询创建结果恢复。
- 活动库存核对使用有效占用订单数，不能把已关闭历史订单也计入占用。

```sql
SELECT s.voucher_id,s.total_stock,s.stock,
       COALESCE(SUM(o.status IN (1,2,3)),0) AS occupied,
       s.total_stock-s.stock-COALESCE(SUM(o.status IN (1,2,3)),0) AS difference
FROM tb_seckill_voucher s
LEFT JOIN tb_voucher_order o ON o.voucher_id=s.voucher_id
GROUP BY s.voucher_id,s.total_stock,s.stock;
```

difference 应为 0。补货、普通售后退款和分库存桶没有包含在本次规则中，不能绕过事务直接修改 stock。

## 支付网关与故障窗口

PaymentGateway 抽象 provider 操作。MockPaymentGateway 使用 mock_payment_ledger 表模拟独立的外部事务：

1. 本地订单锁内创建唯一支付流水；相同订单再次请求返回已有流水。
2. 网关按 paymentNo 幂等扣款，并在独立 REQUIRES_NEW 事务提交。
3. 本地处理回调/核验结果，将支付事实反映到订单。
4. 若第 2 步完成而第 3 步丢失，定时核验查询网关并继续处理。
5. 退款任务使用固定 refundNo；网关退款完成但本地 ACK 丢失时，重试相同编号，不重复退款。

模拟网关与业务表处于同一个测试数据库，但提交边界独立；这不是已接入真实支付机构。/payments/callback 校验 HMAC-SHA256 原文签名及 5 分钟时间窗，再核对网关流水与金额；未签名回调不能改变订单。

网关核验按指数退避调度，最长一小时，可信回调可立即处理；对未确认结果持续保留恢复能力，不根据短期“未查到”擅自退款或释放库存。回调与查询最终都进入同一事务状态机。

## 事件与缓存

seckill_order_outbox 现在为每个事件分配 event_id，以 (order_id,event_version) 唯一约束保证一次状态迁移对应一次事件。事件包括：

- ORDER_CREATED
- ORDER_PAID
- ORDER_CLOSED
- ORDER_USED
- REFUND_REQUESTED
- PAYMENT_REFUNDED

Kafka topic 为 coupon.order.lifecycle.v1，消息 key 为 orderId，ID 和版本使用字符串传输。多生产者和重试可能导致重复或乱序，下游应按 eventId 去重，按订单版本处理状态；Kafka ACK 不代表所有下游业务完成。

Kafka 与 Redis 各有独立投递租约、ACK 和重试时间。实例崩溃后租约过期重新领取，旧 token 不能覆盖新投递状态。缓存同步从数据库读取当前库存快照，不用重复消息做裸增减。

商户和券列表缓存另外使用 catalog_cache_task：

- 业务写入和失效意图同事务提交；即刻失效失败后仍能后台重试。
- Canal 处理也登记失效任务，并删除 L2、广播 L1 失效；券跨店铺变更同时失效旧、新店铺列表。
- Redis 回填要求重建锁 token 与失效代数都匹配，旧读和过期锁持有者不能回填或误删新锁。
- L1 回填与本地失效通过同一代数锁校验；Pub/Sub 重订阅会清空本地缓存。
- L1 TTL 分别为商户 10 秒、券列表 5 秒，用于限制失效消息丢失时的陈旧窗口。读开始较早的并发请求仍可能返回旧快照。
- 等待重建超时返回繁忙，只有明确空值记录才表示不存在。

## 页面与接口

已有 hmdp 和 hmdp-classic 两套页面均可使用：

- merchant.html：按所属店铺发布活动、输入核销码核销；STAFF 只能核销。
- shop-detail.html：浏览和抢购，提供订单入口。
- orders.html：查看自己的订单、模拟支付、关闭未支付订单、查看核销码与退款状态。
- info.html：提供我的订单及商家工作台入口。

| 方法与路径 | 用途 |
|---|---|
| POST /voucher/seckill | OWNER 发布本店活动 |
| POST /voucher-order/seckill/{id} | Kafka 异步受理，必需的 Idempotency-Key 在重试时复用 |
| GET /voucher-order/seckill/{id}/result | 按当前用户及券恢复创建结果 |
| GET /orders?size=20&beforeId=... | 自己的订单，按创建时间和 ID 游标分页 |
| GET /orders/{id} | 自己的订单及支付详情，一条查询读取一致快照 |
| POST /orders/{id}/payment | 创建/查询唯一支付流水 |
| POST /payments/{paymentNo}/simulate | 当前用户模拟支付，仅开关启用时有效 |
| POST /payments/callback | 验签并核对网关事实的回调入口 |
| POST /orders/{id}/close | 关闭自己的未支付订单 |
| GET /merchant/shops | 当前商家的可操作店铺 |
| POST /merchant/shops/{shopId}/redemptions | OWNER/STAFF 核销本店订单 |

旧 /voucher-order/{id}/cancel 保留为“取消下单请求”的拒绝接口；关闭已经创建的未支付订单使用 /orders/{id}/close。

## 环境升级与角色配置

本次开发只运行隔离测试库，未迁移运行中的业务库。升级时暂停旧入口，排空旧任务/投递并停止旧写入实例：

1. 若尚未安装，同日先执行 2026-09-12-seckill-order-outbox.sql。
2. 执行一次 2026-09-12-trade-lifecycle.sql。
3. 配置商家账户、店铺成员关系和模拟支付开关后重启应用。
4. 新建库的 hmdp.sql 已包含全部结构，不重复执行这些增量补丁。

迁移不会猜测存量订单的原始成交价或支付截止时间，存量订单保留 lifecycle_managed=0，仅供查询，核对后另行迁移。total_stock 根据切换时可售库存与有效占用订单建立基线，不声称恢复未知的原始发放量。

商家账号应由运营授权，不能通过公开接口自助提权。先通过正常登录获得用户 ID，再由维护者配置：

```sql
-- 替换为已经核对的真实账号与店铺 ID；下列数字仅为示例。
INSERT INTO merchant_account(user_id,enabled) VALUES (1001,TRUE);
INSERT INTO merchant_shop_member(shop_id,user_id,role) VALUES (1,1001,'OWNER');
-- 核销员也需启用 merchant_account，并分配 STAFF 店铺关系。
```

演示配置：

```bash
export HMDP_MOCK_PAYMENT_ENABLED=true
# 设置至少 32 字符的独立随机密钥，勿提交到 Git：
export HMDP_MOCK_CALLBACK_SECRET='replace-with-your-random-secret-at-least-32-chars'
# 不使用 AI 时显式关闭模型及业务入口：
export HMDP_AI_ENABLED=false
export HMDP_AI_MODEL_CHAT=none
export AI_API_KEY=unused
mvn spring-boot:run
```

JWT 密钥、数据库凭据与模拟回调密钥应通过环境配置；模拟网关默认关闭，不能对外宣称真实支付能力。

## 调度与监控

本地调度默认启用；切换 XXL-JOB 时应配置以下任务：

- seckillOrderEventPublishJob
- seckillOrderCacheSyncJob
- couponCloseExpiredJob
- couponPaymentReconcileJob
- couponRefundJob
- catalogCacheSyncJob

关注 hmdp.seckill.order.events、hmdp.coupon.lifecycle、缓存命中层级及数据库连接池等待；同时检查未完成事件/退款数与最老记录年龄。随机 token 隔离过期任务，不应通过伪造完成标记清理积压。

数据库事务可靠性还依赖已确认提交的持久化和安全切主，测试不等同于已经验证生产主从切换。

## 复现与验收

```bash
mvn clean test
node scripts/test-seckill-client.cjs
bash scripts/test-seckill.sh
```

集成脚本启动独立 MySQL/Redis/Kafka（13388/16388/19092），全量测试包含随机端口的真实 Spring Boot HTTP 服务。结束后关闭自己启动的进程并保留日志，不复用或停止正常业务服务。

也可对已经授权和启用模拟网关的演示环境运行：

```bash
export HMDP_DEMO_BASE_URL=http://127.0.0.1:8081
export HMDP_DEMO_SHOP_ID=1
export HMDP_DEMO_MERCHANT_TOKEN='merchant-jwt'
export HMDP_DEMO_BUYER_TOKEN='buyer-jwt'
python3 scripts/demo-coupon-flow.py
```

该脚本会创建真实的演示活动和订单（模拟支付），需要使用测试环境。脚本本身也在 HTTP 集成测试中执行验证。

验收覆盖库存竞争、同用户并发、金额快照、商家越权、支付/关闭竞争、重复与错误签名回调、迟到支付退款、网关已完成但 ACK 丢失、并发核销、缓存锁与回填失效、过期任务 ACK、事件投递恢复。故障窗口部分通过跳过 ACK 或注入异常模拟；不将其包装成生产灾备或第三方支付认证。

最新验证记录见 [coupon-lifecycle-validation.md](coupon-lifecycle-validation.md)，简历精简稿见 [resume.md](resume.md)。
