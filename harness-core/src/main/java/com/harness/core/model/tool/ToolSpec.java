package com.harness.core.model.tool;

/**
 * 纯自研工具规格定义（零 Spring AI @Tool 依赖，对标 ba/core/runtime/types.py ToolSpec）。
 *
 * <p>无论是本地 Java 内置工具、Docker 沙盒工具，还是远程 MCPHub 聚合的外部 MCP Server 工具，
 * 全部统一表示为「名称 + 描述 + 标准 JSON Schema」，实现彻底的协议无关与热插拔。</p>
 *
 * @param name            提供方内部的本地工具名（如 updatePlan、searchKnowledge、plot_arrow）
 * @param displayName     面向前端 UI / 轨迹面板的可读中文名称
 * @param description     面向大模型的工具用途与使用约束说明
 * @param inputSchemaJson 标准 JSON Schema（object 类型），为空时默认空对象 schema
 */
public record ToolSpec(
        String name,
        String displayName,
        String description,
        String inputSchemaJson
) {
    public static final String EMPTY_OBJECT_SCHEMA = "{\"type\":\"object\",\"properties\":{}}";

    public ToolSpec {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("ToolSpec.name 不能为空");
        }
        name = name.trim();
        displayName = (displayName == null || displayName.isBlank()) ? name : displayName.trim();
        description = description != null ? description.trim() : "";
        inputSchemaJson = (inputSchemaJson == null || inputSchemaJson.isBlank())
                ? EMPTY_OBJECT_SCHEMA
                : inputSchemaJson.trim();
    }

    public static ToolSpec of(String name, String displayName, String description, String inputSchemaJson) {
        return new ToolSpec(name, displayName, description, inputSchemaJson);
    }
}
