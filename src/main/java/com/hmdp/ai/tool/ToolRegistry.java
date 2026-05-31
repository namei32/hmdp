package com.hmdp.ai.tool;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
public class ToolRegistry {

    private final Map<String, BusinessTool> tools = new ConcurrentHashMap<>();
    private final List<BusinessTool> toolBeans;

    public ToolRegistry(List<BusinessTool> toolBeans) {
        this.toolBeans = toolBeans;
    }

    @PostConstruct
    public void init() {
        for (BusinessTool tool : toolBeans) {
            register(tool);
        }
        log.info("ToolRegistry auto-registered {} tools", tools.size());
    }

    public void register(BusinessTool tool) {
        ToolDefinition definition = tool == null ? null : tool.getDefinition();
        if (definition == null || !StringUtils.hasText(definition.getName())) {
            log.warn("Ignore invalid business tool bean: {}", tool);
            return;
        }
        tools.put(definition.getName(), tool);
    }

    public BusinessTool get(String name) {
        return tools.get(name);
    }

    public List<BusinessTool> listAll() {
        return new ArrayList<>(tools.values());
    }

    public List<ToolDefinition> listDefinitions() {
        List<ToolDefinition> defs = new ArrayList<>();
        for (BusinessTool tool : tools.values()) {
            defs.add(tool.getDefinition());
        }
        return defs;
    }
}
