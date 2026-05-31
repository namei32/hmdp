package com.hmdp.ai.tool;

import java.util.Map;

/**
 * Business capability exposed to AI tools.
 * Spring AI adapts these capabilities to model tools and MCP server tools.
 */
public interface BusinessTool {

    ToolDefinition getDefinition();

    ToolResult execute(Map<String, Object> args);
}
