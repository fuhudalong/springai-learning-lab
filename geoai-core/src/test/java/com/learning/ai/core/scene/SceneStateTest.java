package com.learning.ai.core.scene;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SceneState 4 原语状态机纯单元测试（零 Spring、零数据库，毫秒级验证图层级联与递归 Merge）。
 */
class SceneStateTest {

    @Test
    void upsertFeatureAutoCreatesVectorLayerAndPreservesMetadata() {
        SceneState state = SceneState.empty();
        state.apply(ScenePatch.upsert(
                "mil-1",
                "military.unit",
                "layer-red",
                "第7兵团",
                "red infantry | coord=(118.7800, 32.0400)",
                Map.of("lng", 118.78, "lat", 32.04, "faction", "red", "unitType", "infantry", "color", "#ef4444")
        ));

        assertTrue(state.hasLayer("layer-red"));
        SceneNode layer = state.getNode("layer-red");
        assertEquals("layer.vector", layer.kind());
        assertTrue(layer.isVisible());
        assertEquals(1.0, layer.opacity());

        SceneNode unit = state.getNode("mil-1");
        assertNotNull(unit);
        assertEquals("layer-red", unit.layerId());
        assertEquals("infantry", unit.spec().get("unitType"));
    }

    @Test
    void patchDeepMergesSpecWithoutDroppingSiblingProperties() {
        SceneState state = SceneState.empty();
        state.apply(ScenePatch.upsert(
                "m-1",
                "geo.marker",
                "layer-poi",
                "南京",
                "颜色=yellow | coord=(118.7969, 32.0603)",
                Map.of("lng", 118.7969, "lat", 32.0603, "color", "yellow")
        ));

        state.apply(ScenePatch.patch("m-1", "南京市", null, Map.of("color", "cyan")));

        SceneNode updated = state.getNode("m-1");
        assertEquals("南京市", updated.name());
        assertEquals("cyan", updated.spec().get("color"));
        assertEquals(118.7969, updated.spec().get("lng"));
        assertEquals(32.0603, updated.spec().get("lat"));
    }

    @Test
    void removeLayerCascadesToChildrenWithoutAffectingOtherLayers() {
        SceneState state = SceneState.replay(List.of(
                ScenePatch.upsertLayer("layer-red", "layer.vector", "红方", "矢量图层", Map.of("visible", true, "opacity", 1.0)),
                ScenePatch.upsertLayer("layer-blue", "layer.vector", "蓝方", "矢量图层", Map.of("visible", true, "opacity", 1.0)),
                ScenePatch.upsert("u-red", "military.unit", "layer-red", "红方主力", "", Map.of("lng", 118.0, "lat", 32.0)),
                ScenePatch.upsert("u-blue", "military.unit", "layer-blue", "蓝方阵地", "", Map.of("lng", 119.0, "lat", 31.0))
        ));

        state.apply(ScenePatch.remove("layer-blue"));

        assertFalse(state.hasNode("layer-blue"));
        assertFalse(state.hasNode("u-blue"));
        assertTrue(state.hasNode("layer-red"));
        assertTrue(state.hasNode("u-red"));
    }

    @Test
    void clearLayerAndClearAllPreserveSystemSlots() {
        SceneState state = SceneState.replay(List.of(
                ScenePatch.upsertSystem("$basemap", "sys.basemap", "carto_dark", "carto_dark", Map.of("provider", "carto_dark")),
                ScenePatch.upsertSystem("$environment", "sys.environment", "dusk", "dusk", Map.of("timeOfDay", "dusk")),
                ScenePatch.upsert("m-1", "geo.marker", "layer-a", "A点", "", Map.of("lng", 116.0, "lat", 39.0)),
                ScenePatch.upsert("m-2", "geo.marker", "layer-b", "B点", "", Map.of("lng", 121.0, "lat", 31.0))
        ));

        // 单层清空：保留 layer-a 容器和 layer-b 全部数据
        state.apply(ScenePatch.clearLayer("layer-a"));
        assertTrue(state.hasLayer("layer-a"));
        assertFalse(state.hasNode("m-1"));
        assertTrue(state.hasNode("m-2"));

        // 全图清空：清掉所有业务图层和要素，保留系统槽位
        state.apply(ScenePatch.clearAll());
        assertFalse(state.hasLayer("layer-a"));
        assertFalse(state.hasLayer("layer-b"));
        assertFalse(state.hasNode("m-2"));
        assertTrue(state.hasNode("$basemap"));
        assertTrue(state.hasNode("$environment"));
    }

    @Test
    void summaryGroupsByLayerAndFoldsHiddenLayers() {
        SceneState state = SceneState.replay(List.of(
                ScenePatch.upsertLayer("layer-red", "layer.vector", "红方进攻", "矢量图层", Map.of("visible", true, "opacity", 1.0)),
                ScenePatch.upsert("a-1", "military.arrow", "layer-red", "中路突击", "red进攻箭头", Map.of("color", "#ef4444")),
                ScenePatch.upsertLayer("layer-blue", "layer.vector", "蓝方防线", "矢量图层", Map.of("visible", false, "opacity", 0.5)),
                ScenePatch.upsert("z-1", "military.zone", "layer-blue", "长江南岸防线", "blue防线", Map.of("color", "#3b82f6"))
        ));

        String summary = state.toSummaryText();
        assertTrue(summary.contains("红方进攻"));
        assertTrue(summary.contains("中路突击"));
        assertTrue(summary.contains("蓝方防线"));
        assertTrue(summary.contains("[已隐藏折叠]"));
        assertFalse(summary.contains("长江南岸防线"));

        // snapshot 有序：系统槽位 -> 图层 -> 要素
        List<SceneNode> snap = state.snapshot();
        assertEquals(4, snap.size());
        assertTrue(snap.get(0).isLayer());
        assertTrue(snap.get(1).isLayer());
        assertFalse(snap.get(2).isLayer());
    }
}
