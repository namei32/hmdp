package com.hmdp.ai.service;

import com.hmdp.ai.tool.BusinessTool;
import com.hmdp.ai.tool.ToolRegistry;
import com.hmdp.ai.tool.ToolResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HmdpCustomerToolsTest {

    private HmdpCustomerTools customerTools;

    @Mock
    private ToolRegistry toolRegistry;
    @Mock
    private BusinessTool businessTool;

    @BeforeEach
    void setUp() {
        customerTools = new HmdpCustomerTools(toolRegistry);
    }

    @Test
    void executeShouldReturnStructuredErrorWhenToolIsMissing() {
        when(toolRegistry.get("get_help")).thenReturn(null);

        String result = customerTools.getHelp();

        assertThat(result)
                .contains("\"type\":\"tool_error\"")
                .contains("\"tool\":\"get_help\"")
                .contains("工具未注册");
    }

    @Test
    void executeShouldReturnStructuredErrorWhenToolReturnsFailure() {
        when(toolRegistry.get("get_help")).thenReturn(businessTool);
        when(businessTool.execute(anyMap())).thenReturn(ToolResult.fail("参数错误"));

        String result = customerTools.execute("get_help", new HashMap<>());

        assertThat(result)
                .contains("\"type\":\"tool_error\"")
                .contains("参数错误");
    }

    @Test
    void executeShouldReturnStructuredErrorWhenToolThrowsException() {
        when(toolRegistry.get("query_shop")).thenReturn(businessTool);
        when(businessTool.execute(anyMap())).thenThrow(new IllegalStateException("database down"));

        String result = customerTools.execute("query_shop", Map.of("action", "query_by_id"));

        assertThat(result)
                .contains("\"type\":\"tool_error\"")
                .contains("工具执行失败")
                .contains("database down");
    }
}
