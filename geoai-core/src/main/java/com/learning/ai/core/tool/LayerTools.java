package com.learning.ai.core.tool;

import com.learning.ai.core.scene.SceneNode;
import com.learning.ai.core.scene.ScenePatch;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GIS 图层管理工具（4 合 1 正交入口：upsert / update / remove / clear）。
 *
 * <p>底层完全复用通用 4 原语 {@link ScenePatch}，减少工具数量以防模型选错工具。</p>
 */
public class LayerTools {

    private final SceneActionRecorder recorder;

    public LayerTools(SceneActionRecorder recorder) {
        this.recorder = recorder;
    }

    @Tool(description = "统一管理地图业务图层（创建、改显隐/透明度/名称、删除整层或清空层内要素）。"
            + "op 必填：upsert（创建或配置图层）| update（修改已有图层显隐/透明度/名称）| remove（级联删除整层及全部要素）| clear（清空层内要素但保留空图层）。")
    public String manageLayer(
            @ToolParam(description = "操作类型：upsert | update | remove | clear") String op,
            @ToolParam(description = "图层唯一 ID，建议英文短横线，如 layer-red、layer-blue、layer-poi") String layerId,
            @ToolParam(description = "图层中文名称（upsert 创建或 update 改名时传）", required = false) String name,
            @ToolParam(description = "是否可见：true 显示 / false 隐藏（不改传 null）", required = false) Boolean visible,
            @ToolParam(description = "透明度 0.0~1.0（不改传 null）", required = false) Double opacity
    ) {
        String safeOp = op == null ? "" : op.trim().toLowerCase();
        if (layerId == null || layerId.isBlank() || layerId.trim().startsWith("$")) {
            return "图层 ID 无效（不能为空且不能以 $ 开头）。";
        }
        String id = layerId.trim();

        return switch (safeOp) {
            case "upsert" -> handleUpsert(id, name, visible, opacity);
            case "update" -> handleUpdate(id, name, visible, opacity);
            case "remove" -> handleRemove(id);
            case "clear" -> handleClear(id);
            default -> "不支持的图层操作 op=" + op + "，可选值：upsert | update | remove | clear。";
        };
    }

    private String handleUpsert(String id, String name, Boolean visible, Double opacity) {
        String safeName = (name == null || name.isBlank()) ? null : name.trim();
        if (recorder.sceneState().hasLayer(id)) {
            Map<String, Object> specPatch = new LinkedHashMap<>();
            if (visible != null) specPatch.put("visible", visible);
            if (opacity != null) specPatch.put("opacity", clamp01(opacity));
            if (safeName != null || !specPatch.isEmpty()) {
                recorder.record(ScenePatch.patch(id, safeName, null, specPatch.isEmpty() ? null : specPatch));
            }
            SceneNode cur = recorder.sceneState().getNode(id);
            return String.format("已更新图层「%s」(layerId=%s, visible=%s, opacity=%.1f)。",
                    cur != null ? cur.name() : id, id,
                    cur == null || cur.isVisible(),
                    cur != null ? cur.opacity() : 1.0);
        }

        String displayName = safeName != null ? safeName : id;
        boolean safeVisible = visible == null || visible;
        double safeOpacity = opacity == null ? 1.0 : clamp01(opacity);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("visible", safeVisible);
        spec.put("opacity", safeOpacity);
        recorder.record(ScenePatch.upsertLayer(id, "layer.vector", displayName, "矢量图层", spec));
        return String.format("已创建图层「%s」(layerId=%s, visible=%s, opacity=%.1f)。",
                displayName, id, safeVisible, safeOpacity);
    }

    private String handleUpdate(String id, String name, Boolean visible, Double opacity) {
        if (!recorder.sceneState().hasLayer(id)) {
            return "未找到图层 layerId=" + id + "，请核对当前场景摘要中的已有图层 ID（若需新建请用 op=upsert）。";
        }
        Map<String, Object> specPatch = new LinkedHashMap<>();
        if (visible != null) specPatch.put("visible", visible);
        if (opacity != null) specPatch.put("opacity", clamp01(opacity));
        String safeName = (name == null || name.isBlank()) ? null : name.trim();
        if (specPatch.isEmpty() && safeName == null) {
            return "未指定要修改的属性（name / visible / opacity 至少传一项）。";
        }
        recorder.record(ScenePatch.patch(id, safeName, null, specPatch.isEmpty() ? null : specPatch));
        SceneNode updated = recorder.sceneState().getNode(id);
        return String.format("已更新图层「%s」(layerId=%s, visible=%s, opacity=%.1f)。",
                updated != null ? updated.name() : id, id,
                updated == null || updated.isVisible(),
                updated != null ? updated.opacity() : 1.0);
    }

    private String handleRemove(String id) {
        if (!recorder.sceneState().hasLayer(id)) {
            return "未找到图层 layerId=" + id + "。";
        }
        recorder.record(ScenePatch.remove(id));
        return "已级联删除图层 " + id + " 及其全部要素。";
    }

    private String handleClear(String id) {
        if (!recorder.sceneState().hasLayer(id)) {
            return "未找到图层 layerId=" + id + "。";
        }
        recorder.record(ScenePatch.clearLayer(id));
        return "已清空图层 " + id + " 内的全部要素。";
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }
}
