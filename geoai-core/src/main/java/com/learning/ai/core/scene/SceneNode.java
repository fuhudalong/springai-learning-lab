package com.learning.ai.core.scene;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;

/**
 * 三维地球统一场景节点（游戏存档中的单个对象，彻底替代旧的硬编码实体模型）。
 *
 * <h3>三类节点约定</h3>
 * <ul>
 *   <li><b>系统槽位</b>（{@code id} 以 {@code "$"} 开头）：{@code $basemap} / {@code $basemap_filter} / {@code $environment} / {@code $camera}；</li>
 *   <li><b>图层容器</b>（{@code kind} 以 {@code "layer."} 开头）：{@code layer.vector}（对应 Cesium CustomDataSource）、未来 {@code layer.3dtiles} / {@code layer.wms}；</li>
 *   <li><b>地图要素</b>（{@code kind} 如 {@code geo.marker} / {@code geo.line} / {@code geo.polygon} / {@code military.arrow} / {@code military.zone} / {@code military.unit}）：通过 {@code layerId} 挂载到所属图层。</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SceneNode(
        String id,
        String kind,
        String layerId,
        String name,
        String summary,
        Map<String, Object> spec
) {
    public boolean isSystemSlot() {
        return id != null && id.startsWith("$");
    }

    public boolean isLayer() {
        return kind != null && kind.startsWith("layer.");
    }

    public boolean isVisible() {
        if (spec == null) {
            return true;
        }
        Object v = spec.get("visible");
        return !(v instanceof Boolean b) || b;
    }

    public double opacity() {
        if (spec == null) {
            return 1.0;
        }
        Object o = spec.get("opacity");
        return o instanceof Number n ? Math.max(0.0, Math.min(1.0, n.doubleValue())) : 1.0;
    }
}
