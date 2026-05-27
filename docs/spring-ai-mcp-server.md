# Spring AI MCP Server

This project uses `spring-ai-starter-mcp-server-webmvc` to expose the existing HMDP AI tools as a standard MCP Server.

## Default Behavior

The MCP Server is disabled by default:

```yaml
spring.ai.mcp.server.enabled: false
```

This keeps local development behavior unchanged and avoids exposing MCP endpoints by accident.

## Enable Locally

Set the environment variable before starting the application:

```powershell
$env:HMDP_MCP_ENABLED = "true"
```

The default transport is Streamable HTTP:

```yaml
spring.ai.mcp.server.protocol: STREAMABLE
spring.ai.mcp.server.streamable-http.mcp-endpoint: /mcp
```

You can override it with:

```powershell
$env:HMDP_MCP_PROTOCOL = "SSE"
```

## Exposed Tools

Tools are registered through `HmdpCustomerTools`, which delegates to the existing `ToolRegistry` and `McpTool` implementations.

Current tools:

- `query_shop`
- `query_voucher`
- `query_order`
- `query_blog`
- `query_user`
- `get_help`

`query_order` and `query_user.get_my_info` still depend on `UserHolder`. If a client calls them without a valid JWT request context, the tool returns a login-required error instead of exposing private data.

## Security Notes

The MCP endpoint is excluded from the normal login interceptor so public tools can work without a browser session. The JWT interceptor still runs first, so clients may pass:

```http
Authorization: Bearer <accessToken>
```

For production, keep `HMDP_MCP_ENABLED=false` unless the endpoint is protected by an API key, JWT policy, local network restriction, or gateway rule.
