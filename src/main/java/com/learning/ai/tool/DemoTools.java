package com.learning.ai.tool;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Tool Calling（工具调用 / 函数调用）示例。
 *
 * 为什么要单独建 tool 包？
 * Tool 是大模型连接“真实世界”的插件（查数据库、查天气、发邮件、调内部微服务）。
 * 将它们与普通 Service 隔离，职责清晰，也方便后续迁移到 MCP (Model Context Protocol) Server。
 */
@Component
public class DemoTools {

    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Tool(description = "获取服务器当前的精确日期和时间")
    public String getCurrentDateTime() {
        return LocalDateTime.now().format(FORMATTER);
    }

    @Tool(description = "根据课程名称查询 Spring AI 学习实验室推荐的学习时长（小时）")
    public String estimateStudyHours(@ToolParam(description = "主题名称，例如 RAG、Tool Calling、ChatMemory") String topic) {
        if (topic == null || topic.isBlank()) {
            return "未提供主题名称，建议先从基础对话开始，约 2 小时。";
        }
        String lower = topic.toLowerCase();
        if (lower.contains("rag")) {
            return "RAG（检索增强生成）建议投入 6~8 小时，重点掌握切片策略与向量检索。";
        }
        if (lower.contains("tool") || lower.contains("mcp")) {
            return "Tool Calling / MCP 建议投入 4~6 小时，重点掌握参数描述与安全校验。";
        }
        if (lower.contains("memory")) {
            return "ChatMemory 多轮记忆建议投入 2~3 小时，重点掌握窗口裁剪与持久化。";
        }
        return "主题「" + topic + "」建议先安排 3~4 小时完成最小可运行 Demo。";
    }
}
