package com.hmdp.ai.config;

import com.hmdp.ai.service.HmdpCustomerTools;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class McpServerConfig {

    @Bean
    @ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = "enabled", havingValue = "true")
    public ToolCallbackProvider hmdpMcpToolCallbackProvider(HmdpCustomerTools hmdpCustomerTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(hmdpCustomerTools)
                .build();
    }
}
