package com.learning.ai.core.model;

import java.util.List;

/**
 * GeoAI 多工具 Agent 执行返回值（reply + 本轮动作指令队列）。
 */
public record GeoAgentResponse(
        String reply,
        List<MapAction> actions
) {
}
