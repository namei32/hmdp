# XXL-JOB 接入说明

本项目已低风险接入 XXL-JOB，默认不启用。不开启时仍然使用 Spring `@Scheduled`，本地开发不需要启动 XXL-JOB Admin。

## 依赖与配置

项目引入：

```xml
<dependency>
    <groupId>com.xuxueli</groupId>
    <artifactId>xxl-job-core</artifactId>
    <version>${xxl-job.version}</version>
</dependency>
```

执行器配置在 `xxl.job.*`：

```yaml
xxl:
  job:
    enabled: false
    admin:
      addresses: http://127.0.0.1:8080/xxl-job-admin
    executor:
      app-name: hmdp-job-executor
      port: 9999
      log-path: ./logs/xxl-job
```

## 启用方式

启动 XXL-JOB Admin 后，设置：

```bash
export HMDP_XXL_JOB_ENABLED=true
export HMDP_XXL_JOB_ADMIN_ADDRESSES='http://127.0.0.1:8080/xxl-job-admin'
```

多实例部署并由 XXL-JOB 接管调度时，建议关闭本地 `@Scheduled`，避免同一任务被本地调度和 XXL-JOB 同时触发：

```bash
export HMDP_LOCAL_SCHEDULER_ENABLED=false
```

## 已暴露 JobHandler

在 XXL-JOB Admin 中创建执行器：

```text
AppName: hmdp-job-executor
```

然后创建任务，运行模式选择 `BEAN`，JobHandler 填：

```text
messageOutboxPublishJob
```

用途：扫描 `message_outbox` 的 `INIT/FAILED/SENDING` 消息并投递 Kafka。

### 秒杀同步确认协议

当前交易链路使用以下 BEAN Handler：

- `seckillOrderEventPublishJob`：投递已成立订单的 Kafka 事件。
- `seckillOrderCacheSyncJob`：从已提交 Outbox 同步 Redis 买家结果与库存快照。
- `couponCloseExpiredJob`：关闭过期未支付订单。
- `couponPaymentReconcileJob`：主动查询模拟网关，恢复遗漏回调。
- `couponRefundJob`：执行持久化的幂等退款补偿。
- `catalogCacheSyncJob`：恢复商户/券列表缓存失效。

事件发布及事件缓存同步本地默认间隔为 250ms、500ms；关单、支付核验、退款与目录缓存任务默认每秒检查。关闭 `hmdp.scheduler.local-enabled` 后必须配置以上全部任务；即时唤醒不能替代持久化轮询。正式订单通过关单事务归还库存；未建单请求需要先在 MySQL 持久化终止状态及释放 Outbox，再释放 Redis。消息投递失败不能直接回补库存。

停用旧 `seckillTaskPublishJob`、`seckillTaskSyncJob`、`seckillTaskReconcileJob` 与 `seckillOrderReconciliationJob`。旧协议需先排空再切换。升级和容量配置见 [优惠券完整链路](coupon-lifecycle.md)。

## 面试说明

`@Scheduled` 适合单机和学习项目；XXL-JOB 更适合多实例生产环境，因为它提供调度中心、执行日志、失败重试、路由策略和分片执行。本项目保留本地调度作为默认开发模式，生产环境可以切换为 XXL-JOB 统一调度。

## Redis 预占版本新增任务

`couponReservationRepairJob` 执行待发送租约补发、超时请求终止与释放 Outbox。停用本地调度时必须配置本任务。参考 [当前完整链路](redis-reservation-chain.md)。
