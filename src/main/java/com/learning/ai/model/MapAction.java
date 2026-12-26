package com.learning.ai.model;

import java.util.Map;

/**
 * 后端 Spring AI 与前端 Cesium 之间的“动作契约”（Cesium 指令集 ISA，前后端一一对应）。
 *
 * - FLY_TO          : 飞到指定经纬度并可选添加标注点（带 entityId）
 * - ADD_MARKER      : 添加带 entityId 的标注点
 * - ADD_GEOJSON     : 渲染带 entityId 的标准 RFC 7946 GeoJSON 矢量图形（点/线/面）
 * - UPDATE_ENTITY   : 按 entityId 修改已有实体的颜色或标签（如“把刚才那条线改成红色”）
 * - REMOVE_ENTITY   : 按 entityId 删除单个实体（而不是全部清空）
 * - UPDATE_STYLE    : 动态调整底图配色/主题滤镜
 * - SET_ENVIRONMENT : 动态切换环境光照（黎明/正午/黄昏/午夜）、雾效与大气层
 * - CLEAR_MARKERS   : 清空地图上所有标注点与 GeoJSON 图层
 * - RESET_VIEW      : 回到中国上空默认视角
 */
public record MapAction(
        String action,
        String entityId,
        Double lng,
        Double lat,
        Double height,
        String label,
        String color,
        Map<String, Object> geojson,
        Map<String, Object> style
) {
}
