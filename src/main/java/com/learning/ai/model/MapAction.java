package com.learning.ai.model;

/**
 * 后端 Spring AI 与前端 Cesium 之间的“动作契约”（前后端一一对应）。
 *
 * 为什么要定义这个 Record？
 * 大模型擅长理解自然语言，不擅长直接操作前端 Canvas。
 * 所以我们让大模型把用户的一句话翻译成“结构化指令 JSON”，前端拿到后只管执行 Cesium API：
 * - FLY_TO: 飞到指定经纬度并可选添加标注点
 * - ADD_MARKER: 仅在指定经纬度添加一个标注点
 * - CLEAR_MARKERS: 清空地图上所有标注点
 * - RESET_VIEW: 回到中国上空默认视角
 * - CHAT: 普通问答，不动地图
 */
public record MapAction(
        String action,
        Double lng,
        Double lat,
        Double height,
        String label,
        String color,
        String reply
) {
}
