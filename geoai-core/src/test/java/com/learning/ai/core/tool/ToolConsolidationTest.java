package com.learning.ai.core.tool;

import com.learning.ai.core.scene.SceneNode;
import com.learning.ai.core.scene.SceneState;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 收口后的正交工具集纯单元测试（验证工具数量不超标、一次调用多槽位配置与生命周期操作）。
 */
class ToolConsolidationTest {

    @Test
    void coreMapToolsStayCompactAndUnique() {
        SceneActionRecorder recorder = new SceneActionRecorder(SceneState.empty());
        Toolset toolset = Toolset.from(List.of(
                new LayerTools(recorder),
                new EntityPlotTools(recorder),
                new MilitaryPlotTools(recorder),
                new GlobeControlTools(recorder)
        ));
        // 1 (manageLayer) + 5 (EntityPlotTools) + 3 (MilitaryPlotTools) + 2 (setCamera + configureGlobe) = 11
        assertEquals(11, toolset.size());
    }

    @Test
    void configureGlobeUpdatesBasemapFilterAndEnvironmentInOneCall() {
        SceneActionRecorder recorder = new SceneActionRecorder(SceneState.empty());
        GlobeControlTools globe = new GlobeControlTools(recorder);

        String reply = globe.configureGlobe(
                "carto_dark", null, "night", 0.4, null, null, "dusk", true, false
        );

        assertTrue(reply.contains("底图=carto_dark"));
        assertEquals(3, recorder.getPatches().size());
        SceneState state = recorder.sceneState();
        assertEquals("carto_dark", state.getNode("$basemap").spec().get("provider"));
        assertEquals("night", state.getNode("$basemap_filter").spec().get("theme"));
        assertEquals(0.4, state.getNode("$basemap_filter").spec().get("brightness"));
        assertEquals("dusk", state.getNode("$environment").spec().get("timeOfDay"));
        assertEquals(true, state.getNode("$environment").spec().get("enableLighting"));
        assertEquals(false, state.getNode("$environment").spec().get("enableFog"));
    }

    @Test
    void manageLayerAndManageEntityHandleFullLifecycle() {
        SceneActionRecorder recorder = new SceneActionRecorder(SceneState.empty());
        LayerTools layers = new LayerTools(recorder);
        EntityPlotTools entities = new EntityPlotTools(recorder);

        layers.manageLayer("upsert", "layer-red", "红方进攻", true, 1.0);
        layers.manageLayer("upsert", "layer-blue", "蓝方防线", true, 0.8);

        String addReply = entities.addMarker(118.78, 32.04, "南京", "red", "layer-red");
        String entityId = addReply.substring(addReply.indexOf("id=") + 3, addReply.indexOf(", layer="));

        // 改色 + 跨图层迁移
        entities.manageEntity("update", entityId, "cyan", "南京前指", "layer-blue");
        SceneNode moved = recorder.sceneState().getNode(entityId);
        assertEquals("cyan", moved.spec().get("color"));
        assertEquals("南京前指", moved.name());
        assertEquals("layer-blue", moved.layerId());

        // 隐藏并调透明度
        layers.manageLayer("update", "layer-blue", null, false, 0.5);
        SceneNode blue = recorder.sceneState().getNode("layer-blue");
        assertFalse(blue.isVisible());
        assertEquals(0.5, blue.opacity());

        // 级联删蓝方层 -> 要素跟着删除，红方层仍在
        layers.manageLayer("remove", "layer-blue", null, null, null);
        assertFalse(recorder.sceneState().hasNode("layer-blue"));
        assertFalse(recorder.sceneState().hasNode(entityId));
        assertTrue(recorder.sceneState().hasLayer("layer-red"));
    }

    @Test
    void setCameraSupportsFlyAndResetWithoutSideEffectMarkers() {
        SceneActionRecorder recorder = new SceneActionRecorder(SceneState.empty());
        GlobeControlTools globe = new GlobeControlTools(recorder);

        globe.setCamera("fly", 116.397, 39.908, 3000.0);
        assertTrue(recorder.sceneState().hasNode("$camera"));
        assertEquals(1, recorder.sceneState().snapshot().size()); // 只有 $camera，无副作用打点

        globe.setCamera("reset", null, null, null);
        assertFalse(recorder.sceneState().hasNode("$camera"));
    }
}
