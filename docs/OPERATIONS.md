> Redis 预占版本新增 2026-09-19 数据迁移、Kafka v2 Topic 与 couponReservationRepairJob。活动恢复与 Redis 持久化要求见 [当前链路](redis-reservation-chain.md)。

> 抢购入口已切换为 Kafka 异步受理。新增表迁移、Topic 配置、DLT 查询/重放与故障处理见 [Kafka 抢购链路](kafka-purchase-chain.md)。下列生命周期和缓存维护规则继续适用，历史同步入口描述不再适用。

# 运维与测试说明

## 健康检查

项目已接入 Spring Boot Actuator，默认暴露：

- `GET /actuator/health`
- `GET /actuator/info`
- `GET /actuator/metrics`

容器或网关探活可以优先使用：

- `GET /actuator/health/liveness`
- `GET /actuator/health/readiness`

## 秒杀启动检查与事件恢复

完整交易链路要求库存版本、订单快照、生命周期事件、支付/退款/核销、商家授权及缓存失效任务表。应用初始化会校验结构，并拒绝在旧任务仍处于 ACCEPTED 或待 Redis 收尾时启动。已有数据库须先停流、排空并停止旧写入实例，再执行一次增量迁移：

```bash
mysql --host=127.0.0.1 --port=3306 --user=root --password hmdp \
  < src/main/resources/db/patches/2026-09-12-seckill-order-outbox.sql
```

继续执行尚未安装的 `src/main/resources/db/patches/2026-09-12-trade-lifecycle.sql`。新建库的 hmdp.sql 已包含全部结构，不要重复执行 ADD COLUMN 补丁。完整切换、商家授权和模拟支付配置见[优惠券完整链路](coupon-lifecycle.md)。不要用全量建库脚本修复已有业务库。

## 关键指标

秒杀事件发送与缓存同步：

```text
hmdp.seckill.order.events{action="published"}
hmdp.seckill.order.events{action="cache_synced"}
hmdp.seckill.order.events{action="publish_retry"}
hmdp.seckill.order.events{action="cache_retry"}
hmdp.seckill.order.events{action="publish_scan_error"}
hmdp.seckill.order.events{action="cache_scan_error"}
```

还需监控 seckill_order_outbox 中两个目的地各自未完成事件数量与最老事件年龄。Kafka 或 Redis 故障不应改变已成立的订单，也不能通过直接增加库存解决投递积压。

生命周期计数为 `hmdp.coupon.lifecycle`，包括退款完成、退款重试、支付核验失败与关单检查。退款积压以 `coupon_refund.state=READY` 的数量及最老记录年龄为准。

AI 客服耗时：

```text
hmdp.ai.chat.duration{result="success",exception="none"}
hmdp.ai.chat.duration{result="error",exception="..."}
```

## AI 与 MCP 开关

AI 客服默认开启，依赖：

```bash
export AI_API_KEY='your-ai-api-key'
```

MCP Server 默认关闭。需要本地调试时再开启：

```bash
export HMDP_MCP_ENABLED=true
```

默认 MCP 地址：

```text
http://localhost:8081/mcp
```

## XXL-JOB

XXL-JOB 默认关闭，本地开发仍使用 Spring `@Scheduled`。

启用 XXL-JOB 执行器：

```bash
export HMDP_XXL_JOB_ENABLED=true
export HMDP_XXL_JOB_ADMIN_ADDRESSES='http://127.0.0.1:8080/xxl-job-admin'
```

由 XXL-JOB 接管调度时，建议关闭本地调度：

```bash
export HMDP_LOCAL_SCHEDULER_ENABLED=false
```

已暴露的 JobHandler：

- `messageOutboxPublishJob`
- `seckillOrderEventPublishJob`
- `seckillOrderCacheSyncJob`
- `couponCloseExpiredJob`
- `couponPaymentReconcileJob`
- `couponRefundJob`
- `catalogCacheSyncJob`

详细说明见 [xxl-job.md](xxl-job.md)。

## 测试

运行全量测试：

```bash
mvn test
```

真实 MySQL、Redis、Kafka 与客户端逻辑回归使用 `bash scripts/test-seckill.sh`。脚本使用独立临时目录和端口，结束后停止自己的服务并保留日志。请确保 Java 21、Maven、Node.js、MySQL、Redis、Kafka 命令已加入 `PATH`。
