# Redis 预占链路验证记录

日期：2026-09-19。命令：`bash scripts/test-seckill.sh`。

- Java：**159 项通过，0 失败、0 错误、0 跳过**。
- 前端逻辑：**24 项通过**（普通版和经典版，包括关闭后使用新请求 ID 再次购买）。
- MySQL、Redis、Kafka 使用临时数据目录和独立端口；HTTP 测试启动真实 Spring Boot 服务。
- 增量迁移验证保留历史关闭订单，同时允许重新购买，仍拒绝第二份有效订单。
- 测量所对应源码 SHA256：`c08efc6c85927d727a29f50f67c0f8db07eb9aa4f0e80259ef298492099b9554`。摘要覆盖 src、scripts、两个正式前端目录；排除本地私有配置。

原始结构化证据：[运行摘要](../performance/redis-reservation-20260919/summary.json)、[逐套件/用例名称](../performance/redis-reservation-20260919/tests.json)、[HTTP 测量](../performance/redis-reservation-20260919/http-measurement.json)。脚本只保存统计和用例名，不上传数据库目录、凭据或完整运行日志。

## 正确性与故障覆盖

| 场景 | 断言 | 测试 |
|---|---|---|
| 80 并发用户、10 张券 | 只有 10 份 Redis 预占、10 笔订单，MySQL 库存为 0 | ReservationChainIntegrationTest |
| 重复请求、不同请求同一用户 | 重复请求不重复预扣，另一请求无法夺取资格 | ReservationChainIntegrationTest |
| 写入订单 Outbox 后故障 | 请求、订单、数据库库存、Outbox 一起回滚；Redis 名额保留，可重试 | ReservationChainIntegrationTest / PurchaseProcessorIntegrationTest |
| 发送失败、租约退出、旧 ACK | 原 ID 补发；旧 token 不能删除新发送任务 | ReservationChainIntegrationTest |
| 取消和建单竞争 | 两条路径读取同一个持久化结果，不会先释放再建单 | ReservationChainIntegrationTest |
| 释放完成但确认丢失 | 重试不重复增加库存 | ReservationChainIntegrationTest |
| 关闭后再次购买、旧回调迟到 | 新订单可以创建；旧回调不移除新占用 | ReservationChainIntegrationTest / CouponLifecycleHttpTest |
| Redis 元数据/占用缺失 | 停止分配或拒绝盲目释放，显式恢复 | ReservationChainIntegrationTest / CouponLifecycleHttpTest |
| Redis 实例身份变化 | 用 run_id 变化模拟，要求暂停并恢复 | ReservationChainIntegrationTest |
| 活动版本切换 | 已建订单保留，未建旧请求被终止，旧补偿不污染新库存 | ReservationChainIntegrationTest / CouponLifecycleHttpTest |
| Redis 错误 key 类型 | 预占/释放在改变库存前拒绝，避免脚本部分写入 | ReservationChainIntegrationTest |
| DLT | 原始错误消息落审计表，跨商家重放被拒绝，修复后按原 ID 重放 | PurchaseConsumerTest / CouponLifecycleHttpTest |
| 支付、关闭、退款、核销 | 重复回调、迟到扣款、退款确认丢失、并发核销及权限回归 | CouponLifecycleHttpTest |
| 查询缓存 | 锁 token/失效代数回填保护；40 并发冷读只回源一次 | CacheFencingIntegrationTest / CouponLifecycleHttpTest |

这些测试包括注入异常、删除指定测试 key 和模拟实例身份变化。没有执行物理掉电、Redis Cluster 主从切换或多 Broker 节点故障测试。

## 完整 HTTP 场景的耗时样本

条件：本地 Darwin arm64、10 逻辑 CPU，Java 21.0.11、MySQL 8.4.11、Redis 8.10.1、Kafka Broker 4.3.1；单 Broker 单副本，活动已初始化，100 个不同用户、20 个 HTTP 工作线程、50 张券。请求最终生成 50 笔订单，其余由入口拒绝。无支付操作。

| 指标 | P50 | P95 | P99 |
|---|---:|---:|---:|
| 全部 100 次接口调用响应 | 11.21 ms | 25.46 ms | 30.14 ms |
| 50 次成功请求：提交到观察到已提交订单 | 100.49 ms | 157.44 ms | 174.66 ms |

落库观察使用数据库查询，目标间隔 10ms，因此包含轮询与调度延迟，不是纯 SQL 事务耗时。全部接口响应样本包含库存售罄拒绝，不能用它代表成功订单的业务完成时间。该场景是短时间正确性和延迟采样，不代表持续 RPS/TPS、最大容量、生产 SLA，也没有前后优化的同条件基线。

## 可复现与限制

再次运行测试会覆盖证据 JSON，并记录新的时间、依赖版本与源码摘要；若结果与本页数字不同，以对应运行 JSON 为准。不要在已有业务数据库上执行 hmdp.sql 以复现测试，脚本自动启动隔离服务。

当前仍使用模拟支付。活动数据库行锁是单热点批次的吞吐限制之一；已实现的有界发送、入口过滤和 Kafka 队列不等于消除了数据库瓶颈。持续容量、真实支付渠道、长期归档和多节点容灾是后续独立工作，详见 [STAR 项目分析](seckill-star-analysis.md)。
