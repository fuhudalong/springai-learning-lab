package com.harness.server.controller;

import com.harness.core.model.tool.RegisteredToolView;
import com.harness.core.spi.ToolRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一工具注册表观测接口（GET /api/tools），为后续 MCPHub 管理台与动态工具热插拔提供实时目录视图。
 */
@RestController
@RequestMapping("/api/tools")
public class ToolController {

    private final ToolRegistry toolRegistry;

    public ToolController(ToolRegistry toolRegistry) {
        this.toolRegistry = toolRegistry;
    }

    @GetMapping
    public Map<String, Object> listTools() {
        List<RegisteredToolView> tools = toolRegistry.listRegisteredTools();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("total", tools.size());
        resp.put("providers", toolRegistry.providerNames());
        resp.put("tools", tools);
        return resp;
    }
}
