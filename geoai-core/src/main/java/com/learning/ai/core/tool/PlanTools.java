package com.learning.ai.core.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.learning.ai.core.model.AgentEvent;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 动态任务进度清单工具（对标 Antigravity / Claude Code 的 update_steps）。
 *
 * <p>核心设计原则：模型每次调用必须传入<b>全量步骤列表</b>直接覆盖前端展示，
 * 避免增量 patch 导致的状态错位或乱序。</p>
 */
public class PlanTools {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> VALID_STATUSES = Set.of("pending", "in_progress", "done", "failed");

    public record PlanStep(String title, String status) {
    }

    private final Consumer<AgentEvent> eventSink;

    public PlanTools(Consumer<AgentEvent> eventSink) {
        this.eventSink = eventSink;
    }

    @Tool(description = "更新当前复杂任务（3步以上）的实时步骤进度清单。每次必须传入完整步骤数组；状态仅限 pending / in_progress / done / failed。简单问答或 1~2 步操作无需调用。")
    public String updatePlan(
            @ToolParam(description = "完整步骤数组，每项包含 title（简洁中文步骤名）和 status（pending/in_progress/done/failed）") List<PlanStep> steps
    ) {
        if (steps == null || steps.isEmpty()) {
            return "步骤列表不能为空。";
        }
        List<Map<String, String>> normalized = new ArrayList<>(Math.min(steps.size(), 12));
        int doneCount = 0;
        for (PlanStep step : steps) {
            if (normalized.size() >= 12 || step == null || step.title() == null || step.title().isBlank()) {
                continue;
            }
            String st = step.status() != null ? step.status().trim().toLowerCase() : "pending";
            if (!VALID_STATUSES.contains(st)) {
                st = "pending";
            }
            if ("done".equals(st)) {
                doneCount++;
            }
            Map<String, String> item = new LinkedHashMap<>();
            item.put("title", step.title().trim());
            item.put("status", st);
            normalized.add(item);
        }
        if (normalized.isEmpty()) {
            return "未提供有效的步骤标题。";
        }
        try {
            String json = JSON.writeValueAsString(normalized);
            if (eventSink != null) {
                eventSink.accept(AgentEvent.planUpdate(json));
            }
            return "已更新任务进度清单（已完成 " + doneCount + "/" + normalized.size() + " 步）。";
        } catch (Exception ex) {
            return "更新任务进度清单失败：" + ex.getMessage();
        }
    }
}
