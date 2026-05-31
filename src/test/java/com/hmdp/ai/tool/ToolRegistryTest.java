package com.hmdp.ai.tool;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ToolRegistryTest {

    @Test
    void initShouldRegisterValidBusinessTools() {
        BusinessTool tool = new FakeTool(ToolDefinition.builder()
                .name("query_shop")
                .description("query shops")
                .inputSchema(Map.of("type", "object"))
                .build());

        ToolRegistry registry = new ToolRegistry(List.of(tool));
        registry.init();

        assertThat(registry.get("query_shop")).isSameAs(tool);
        assertThat(registry.listAll()).containsExactly(tool);
        assertThat(registry.listDefinitions())
                .extracting(ToolDefinition::getName)
                .containsExactly("query_shop");
    }

    @Test
    void registerShouldIgnoreInvalidBusinessTools() {
        ToolRegistry registry = new ToolRegistry(List.of());

        registry.register(null);
        registry.register(new FakeTool(null));
        registry.register(new FakeTool(ToolDefinition.builder().name(" ").build()));

        assertThat(registry.listAll()).isEmpty();
    }

    private static class FakeTool implements BusinessTool {
        private final ToolDefinition definition;

        private FakeTool(ToolDefinition definition) {
            this.definition = definition;
        }

        @Override
        public ToolDefinition getDefinition() {
            return definition;
        }

        @Override
        public ToolResult execute(Map<String, Object> args) {
            return ToolResult.ok("{}");
        }
    }
}
