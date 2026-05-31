# 运维与测试说明

## 健康检查

项目已接入 Spring Boot Actuator，默认暴露：

- `GET /actuator/health`
- `GET /actuator/info`
- `GET /actuator/metrics`

容器或网关探活可以优先使用：

- `GET /actuator/health/liveness`
- `GET /actuator/health/readiness`

## 关键指标

Outbox 发送结果：

```text
hmdp.outbox.messages{topic="seckill.order",result="sent"}
hmdp.outbox.messages{topic="seckill.order",result="failed"}
hmdp.outbox.messages{topic="seckill.order",result="deserialize_failed"}
```

秒杀对账修复动作：

```text
hmdp.seckill.reconciliation.actions{action="persisted_pending_repaired"}
hmdp.seckill.reconciliation.actions{action="pending_compensated"}
hmdp.seckill.reconciliation.actions{action="pending_outbox_requeued"}
hmdp.seckill.reconciliation.actions{action="stale_outbox_requeued"}
hmdp.seckill.reconciliation.actions{action="redis_order_set_repaired"}
```

AI 客服耗时：

```text
hmdp.ai.chat.duration{result="success",exception="none"}
hmdp.ai.chat.duration{result="error",exception="..."}
```

## AI 与 MCP 开关

AI 客服默认开启，依赖：

```powershell
$env:AI_API_KEY = "你的模型服务密钥"
```

MCP Server 默认关闭。需要本地调试时再开启：

```powershell
$env:HMDP_MCP_ENABLED = "true"
```

默认 MCP 地址：

```text
http://localhost:8081/mcp
```

## 测试

运行全量测试：

```powershell
mvn test
```

如果当前终端没有 Maven，可以使用本机 Maven Wrapper 缓存中的 `mvn.cmd`，或把 Maven 加入 PATH。
