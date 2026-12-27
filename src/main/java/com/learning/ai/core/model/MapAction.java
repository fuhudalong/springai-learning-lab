package com.learning.ai.core.model;

import java.util.Map;

/**
 * 后端 Spring AI 与前端 Cesium 之间的“动作契约”（Cesium 指令集 ISA，前后端一一对应）。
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
