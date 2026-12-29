package com.learning.ai.core.tool;

import com.learning.ai.core.scene.SceneNode;
import com.learning.ai.core.scene.ScenePatch;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GIS 图层管理工具集（建图层、控显隐、调透明度、删整层、清指定层）。
 *
 * <p>底层完全复用通用 4 原语 {@link ScenePatch}，不增加任何专属协议类型。</p>
 */
public class LayerTools {

    private final SceneActionRecorder recorder;

    public LayerTools(SceneActionRecorder recorder) {
        this.recorder = recorder;
    }

    @Tool(description = "创建或更新一个业务图层（例如红方作战层 layer-red、蓝方防线层 layer-blue、地标层 layer-poi）。"
            + "创建后可在标绘工具中传入该 layerId，实现分组管理、整层显隐与透明度控制。")
    public String upsertLayer(
            @ToolParam(description = "图层唯一 ID，建议英文短横线，如 layer-red、layer-blue、layer-poi") String layerId,
            @ToolParam(description = "图层中文名称，如：红方进攻部署、蓝方江防防线") String name,
            @ToolParam(description = "是否可见，默认 true", required = false) Boolean visible,
            @ToolParam(description = "透明度 0.0~1.0，默认 1.0", required = false) Double opacity
    ) {
        if (layerId == null || layerId.isBlank() || layerId.trim().startsWith("$")) {
            return "图层 ID 无效（不能为空且不能以 $ 开头）。";
        }
        String id = layerId.trim();
        String safeName = (name == null || name.isBlank()) ? id : name.trim();
        boolean safeVisible = visible == null || visible;
        double safeOpacity = opacity == null ? 1.0 : Math.max(0.0, Math.min(1.0, opacity));

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("visible", safeVisible);
        spec.put("opacity", safeOpacity);

        recorder.record(ScenePatch.upsertLayer(id, "layer.vector", safeName, "矢量图层", spec));
        return String.format("已配置图层「%s」(layerId=%s, visible=%s, opacity=%.1f)。",
                safeName, id, safeVisible, safeOpacity);
    }

    @Tool(description = "修改已有图层的可见性（显隐）、透明度或名称。适合“隐藏蓝方图层”、“把红方透明度调成 0.5”等指令。")
    public String updateLayer(
            @ToolParam(description = "目标图层 ID，可从场景摘要或 getScene 获取") String layerId,
            @ToolParam(description = "是否可见（true 显示 / false 隐藏），不改传 null", required = false) Boolean visible,
            @ToolParam(description = "新透明度 0.0~1.0，不改传 null", required = false) Double opacity,
            @ToolParam(description = "新图层名称，不改传空字符串", required = false) String newName
    ) {
        if (layerId == null || layerId.isBlank() || !recorder.sceneState().hasLayer(layerId.trim())) {
            return "未找到图层 layerId=" + layerId + "，请先查看场景摘要确认已有图层 ID。";
        }
        String id = layerId.trim();
        Map<String, Object> specPatch = new LinkedHashMap<>();
        if (visible != null) {
            specPatch.put("visible", visible);
        }
        if (opacity != null) {
            specPatch.put("opacity", Math.max(0.0, Math.min(1.0, opacity)));
        }
        String safeName = (newName == null || newName.isBlank()) ? null : newName.trim();
        if (specPatch.isEmpty() && safeName == null) {
            return "未指定要修改的图层属性（visible / opacity / newName）。";
        }

        recorder.record(ScenePatch.patch(id, safeName, null, specPatch));
        SceneNode updated = recorder.sceneState().getNode(id);
        return String.format("已更新图层「%s」(layerId=%s, visible=%s, opacity=%.1f)。",
                updated != null ? updated.name() : id, id,
                updated == null || updated.isVisible(),
                updated != null ? updated.opacity() : 1.0);
    }

    @Tool(description = "删除整个图层及其内部的全部要素（不影响其他图层和底图）。")
    public String removeLayer(
            @ToolParam(description = "要删除的图层 ID") String layerId
    ) {
        if (layerId == null || layerId.isBlank() || !recorder.sceneState().hasLayer(layerId.trim())) {
            return "未找到图层 layerId=" + layerId + "。";
        }
        String id = layerId.trim();
        recorder.record(ScenePatch.remove(id));
        return "已级联删除图层 " + id + " 及其全部要素。";
    }

    @Tool(description = "清空指定图层内的全部要素（保留该图层容器以及其他图层）。")
    public String clearLayer(
            @ToolParam(description = "要清空要素的图层 ID") String layerId
    ) {
        if (layerId == null || layerId.isBlank() || !recorder.sceneState().hasLayer(layerId.trim())) {
            return "未找到图层 layerId=" + layerId + "。";
        }
        String id = layerId.trim();
        recorder.record(ScenePatch.clearLayer(id));
        return "已清空图层 " + id + " 内的全部要素。";
    }
}
