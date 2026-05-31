# Spring AI MCP Server

This project uses `spring-ai-starter-mcp-server-webmvc` to expose the existing HMDP AI tools as a standard MCP Server.

The old handwritten MCP-like protocol package `com.hmdp.ai.mcp` has been removed. Spring AI now owns the MCP lifecycle, transport, session handling, `tools/list`, and `tools/call` protocol details.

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

Tools are registered through `HmdpCustomerTools`, which delegates to the existing `ToolRegistry` and `BusinessTool` implementations. `BusinessTool` is an internal domain adapter; Spring AI adapts it into model tools and standard MCP server tools.

Current tools:

- `query_shop`
- `query_voucher`
- `query_order`
- `query_blog`
- `query_user`
- `get_help`

`query_order` and `query_user.get_my_info` still depend on `UserHolder`. If a client calls them without a valid JWT request context, the tool returns a login-required error instead of exposing private data.

## Request Flow

The standard MCP path is:

```text
MCP Client
  -> POST /mcp
  -> Spring AI MCP Server WebMVC transport
  -> ToolCallbackProvider
  -> HmdpCustomerTools @Tool method
  -> ToolRegistry
  -> QueryXXXTool
  -> HMDP business service
  -> JSON tool result
  -> MCP response
```

For `query_shop`, the code path is:

```text
tools/call name=query_shop
  -> HmdpCustomerTools.queryShop(...)
  -> HmdpCustomerTools.execute("query_shop", args)
  -> ToolRegistry.get("query_shop")
  -> QueryShopTool.execute(args)
  -> IShopService
```

## Manual Smoke Test

Start the app with MCP enabled:

```powershell
$env:HMDP_MCP_ENABLED = "true"
```

Then use MCP Inspector or another MCP client to connect to:

```text
http://localhost:8081/mcp
```

The expected flow is:

```text
initialize
tools/list
tools/call query_shop
```

## Security Notes

The MCP endpoint is excluded from the normal login interceptor so public tools can work without a browser session. The JWT interceptor still runs first, so clients may pass:

```http
Authorization: Bearer <accessToken>
```

For production, keep `HMDP_MCP_ENABLED=false` unless the endpoint is protected by an API key, JWT policy, local network restriction, or gateway rule.
