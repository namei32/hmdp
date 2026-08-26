# HMDP（黑马点评）

基于 Java 21 和 Spring Boot 3.5 的点评业务后端。项目覆盖用户认证、商户与优惠券、秒杀下单、博客互动、缓存、消息可靠投递、AI 客服与运维观测等场景。

项目主页：[http://localhost:8080](http://localhost:8080)

## 项目结构

- `src/main/java`：业务代码、配置和消息处理。
- `src/main/resources/db`：基础表结构和增量 SQL 补丁。
- `nginx-1.18.0/html/hmdp`：随 Nginx 打包的前端静态资源。
- `docs`：仍在维护的运维、MCP 与 XXL-JOB 说明。

## 主要能力

- JWT 登录、刷新与注销。
- 商家秒杀券创建使用可扩展的责任链参数校验；创建接口通过 AOP + Redisson 执行锁与带 TTL 的结果标记抑制重复提交，长请求由 Redisson Watchdog 续期。
- 商户查询采用布隆过滤器、Caffeine、Redis 空值缓存及互斥锁双重判定，防护缓存穿透与热点击穿。
- Canal Binlog 监听将店铺和优惠券变更写入 Outbox，并以写后查询快照进行缓存路由与 Kafka 异步通知。
- 优惠券模板提供 ShardingSphere 逻辑表与按商家 ID 的自定义分片算法，避免连续商家 ID 导致数据倾斜。
- Redis Lua 秒杀、Kafka 异步下单、Outbox 重试和一致性对账，避免超卖并保障最终一致性。
- 博客发布、点赞、关注与 Feed 流。
- 可选的 Spring AI 客服与 MCP 工具服务。
- Actuator 指标、Spring `@Scheduled` 与可选 XXL-JOB 调度。

## 本地启动

前置依赖：Java 21、MySQL、Redis、Kafka。默认使用 `dev` Profile；基础表结构在 `src/main/resources/db/hmdp.sql`，增量变更位于 `src/main/resources/db/patches`，应按日期顺序执行。

```bash
export HMDP_DB_PASSWORD='your-password'
export AI_API_KEY='your-ai-api-key'
mvn spring-boot:run
```

服务默认监听 `8081`。常用检查地址：

- 项目主页：`http://localhost:8080`
- `http://localhost:8081/swagger-ui/index.html`
- `http://localhost:8081/actuator/health`

运行测试：

```bash
mvn test
```

可选能力：

- 启用 Canal：设置 `HMDP_CANAL_ENABLED=true` 及 Canal 连接参数；监听器会在后台自动重连。
- 启用优惠券模板分库分表：先执行 `src/main/resources/db/patches/2026-07-24-coupon-template-sharding.sql`，再使用 `HMDP_PROFILE=dev,sharding mvn -Psharding spring-boot:run`。分片 JDBC Driver 的连接信息可通过 `HMDP_SHARDING_DS0_*`、`HMDP_SHARDING_DS1_*` 环境变量配置。

## 运行文档

- [运维与测试说明](docs/OPERATIONS.md)
- [Spring AI MCP Server](docs/spring-ai-mcp-server.md)
- [XXL-JOB 接入说明](docs/xxl-job.md)
- [简历能力与代码映射](docs/resume-architecture.md)
