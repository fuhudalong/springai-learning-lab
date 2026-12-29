package com.learning.ai.core.model;

import com.learning.ai.core.scene.ScenePatch;

import java.util.List;

/**
 * GeoAI 多工具 Agent 执行返回值（reply + 本轮产生的场景变更补丁队列）。
 */
public record GeoAgentResponse(
        String reply,
        List<ScenePatch> patches
) {
}
