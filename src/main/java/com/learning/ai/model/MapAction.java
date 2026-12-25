package com.learning.ai.model;

import java.util.Map;

/**
 * 后端 Spring AI 与前端 Cesium 之间的“动作契约”（Cesium 指令集 ISA，前后端一一对应）。
 *
 * - FLY_TO: 飞到指定经纬度并可选添加标注点
 * - ADD_MARKER: 仅在指定经纬度添加一个标注点
 * - ADD_GEOJSON: 渲染标准 RFC 7946 GeoJSON 矢量图形（点/线/面）
 * - CLEAR_MARKERS: 清空地图上所有标注点与 GeoJSON 图层
 * - RESET_VIEW: 回到中国上空默认视角
 * - CHAT: 普通问答，不动地图
 * （后续军标/态势标绘单独预留 ADD_PLOT，不与标准 GeoJSON 混淆）
 */
public record MapAction(
        String action,
        Double lng,
        Double lat,
        Double height,
        String label,
        String color,
        String reply,
        Map<String, Object> geojson
) {
}
