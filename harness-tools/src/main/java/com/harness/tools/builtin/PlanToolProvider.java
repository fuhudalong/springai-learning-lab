package com.harness.tools.builtin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.harness.core.model.AgentEvent;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.model.tool.ToolSpec;
import com.harness.core.spi.ToolProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 内置任务进度清单工具提供方（无状态单例 Bean，零 Spring AI @Tool 依赖）。
 *
 * <p>通过 {@link ToolCallContext#emit} 将全量步骤 JSON 推送至前端 {@code plan_update} 事件，
 * 彻底告别过去“每请求 new 一个 PlanTools”的耦合写法。</p>
 */
@Component
public class PlanToolProvider implements ToolProvider {

    public static final String PROVIDER_NAME = "builtin";
    public static final String TOOL_UPDATE_PLAN = "updatePlan";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> VALID_STATUSES = Set.of("pending", "in_progress", "done", "failed");

    private static final String UPDATE_PLAN_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "steps": {
                  "type": "array",
                  "description": "完整步骤数组，每项包含 title（简洁中文步骤名）和 status（pending/in_progress/done/failed）",
                  "items": {
                    "type": "object",
                    "properties": {
                      "title": { "type": "string", "description": "简洁中文步骤名" },
                      "status": {
                        "type": "string",
                        "enum": ["pending", "in_progress", "done", "failed"],
                        "description": "步骤当前状态"
                      }
                    },
                    "required": ["title", "status"]
                  }
                }
              },
              "required": ["steps"]
            }
            """;

    private static final List<ToolSpec> SPECS = List.of(
            ToolSpec.of(
                    TOOL_UPDATE_PLAN,
                    "更新执行计划",
                    "更新当前复杂任务（3步以上）的实时步骤进度清单。每次必须传入完整步骤数组；状态仅限 pending / in_progress / done / failed。简单问答或 1~2 步操作无需调用。",
                    UPDATE_PLAN_SCHEMA
            )
    );

    @Override
    public String name() {
        return PROVIDER_NAME;
    }

    @Override
    public boolean isBuiltin() {
        return true;
    }

    @Override
    public List<ToolSpec> listTools() {
        return SPECS;
    }

    @Override
    public ToolResult callTool(String localToolName, Map<String, Object> arguments, ToolCallContext context) {
        if (!TOOL_UPDATE_PLAN.equals(localToolName)) {
            return ToolResult.error("builtin 提供方不支持工具 [" + localToolName + "]");
        }
        return executeUpdatePlan(arguments, context);
    }

    private ToolResult executeUpdatePlan(Map<String, Object> arguments, ToolCallContext context) {
        Object rawSteps = arguments != null ? arguments.get("steps") : null;
        if (!(rawSteps instanceof List<?> stepList) || stepList.isEmpty()) {
            return ToolResult.error("步骤列表 steps 不能为空，请传入包含 {title, status} 的非空数组。");
        }

        List<Map<String, String>> normalized = new ArrayList<>(Math.min(stepList.size(), 12));
        int doneCount = 0;
        for (Object itemObj : stepList) {
            if (normalized.size() >= 12 || !(itemObj instanceof Map<?, ?> stepMap)) {
                continue;
            }
            Object titleObj = stepMap.get("title");
            String title = titleObj != null ? String.valueOf(titleObj).trim() : "";
            if (title.isEmpty()) {
                continue;
            }
            Object statusObj = stepMap.get("status");
            String status = statusObj != null ? String.valueOf(statusObj).trim().toLowerCase() : "pending";
            if (!VALID_STATUSES.contains(status)) {
                status = "pending";
            }
            if ("done".equals(status)) {
                doneCount++;
            }
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("title", title);
            entry.put("status", status);
            normalized.add(entry);
        }

        if (normalized.isEmpty()) {
            return ToolResult.error("未提供有效的步骤标题（title）。");
        }

        try {
            String json = JSON.writeValueAsString(normalized);
            if (context != null) {
                context.emit(AgentEvent.planUpdate(json));
            }
            return ToolResult.ok(
                    "已更新任务进度清单（已完成 " + doneCount + "/" + normalized.size() + " 步）。",
                    Map.of("totalSteps", normalized.size(), "doneSteps", doneCount)
            );
        } catch (Exception ex) {
            return ToolResult.error("更新任务进度清单失败：" + ex.getMessage());
        }
    }
}
