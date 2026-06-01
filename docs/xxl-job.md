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

```powershell
$env:HMDP_XXL_JOB_ENABLED = "true"
$env:HMDP_XXL_JOB_ADMIN_ADDRESSES = "http://127.0.0.1:8080/xxl-job-admin"
```

多实例部署并由 XXL-JOB 接管调度时，建议关闭本地 `@Scheduled`，避免同一任务被本地调度和 XXL-JOB 同时触发：

```powershell
$env:HMDP_LOCAL_SCHEDULER_ENABLED = "false"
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

```text
seckillOrderReconciliationJob
```

用途：扫描秒杀 pending、Outbox 和 DB/Redis 不一致数据，执行重试或补偿。

## 面试说明

`@Scheduled` 适合单机和学习项目；XXL-JOB 更适合多实例生产环境，因为它提供调度中心、执行日志、失败重试、路由策略和分片执行。本项目保留本地调度作为默认开发模式，生产环境可以切换为 XXL-JOB 统一调度。
