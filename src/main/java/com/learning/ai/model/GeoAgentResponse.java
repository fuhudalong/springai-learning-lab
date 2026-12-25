package com.learning.ai.model;

import java.util.List;

/**
 * GeoAI 多工具 Agent 接口返回体（方向 A）。
 *
 * 相比旧版单个 MapAction 的升级点：
 * - reply：大模型在完成多轮 Tool Calling 后给用户的自然语言总结；
 * - actions：大模型本次自主调用地图工具所产生的“动作指令队列”，前端 Cesium 按顺序执行。
 *
 * 好处：用户说一句话，大模型可以自由决定调 0 个、1 个还是连续调 N 个工具，不再被单个 JSON 框死。
 */
public record GeoAgentResponse(
        String reply,
        List<MapAction> actions
) {
}
