package com.learning.ai.core.scene;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;

/**
 * 场景增量变更指令（永远只有 4 个通用原语：UPSERT / PATCH / REMOVE / CLEAR，彻底取代膨胀的 MapAction）。
 *
 * <p>未来无论是加军标、加 3D 建筑物、加热力图还是加轨迹动画，本类与 {@link SceneState} 均无需新增分支。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ScenePatch(
        Op op,
        String id,
        String kind,
        String layerId,
        String name,
        String summary,
        Map<String, Object> spec
) {
    public enum Op {
        UPSERT,
        PATCH,
        REMOVE,
        CLEAR
    }

    public static ScenePatch upsert(
            String id,
            String kind,
            String layerId,
            String name,
            String summary,
            Map<String, Object> spec
    ) {
        return new ScenePatch(Op.UPSERT, id, kind, layerId, name, summary, spec);
    }

    public static ScenePatch upsertSystem(String id, String kind, String name, String summary, Map<String, Object> spec) {
        return new ScenePatch(Op.UPSERT, id, kind, null, name, summary, spec);
    }

    public static ScenePatch upsertLayer(String layerId, String kind, String name, String summary, Map<String, Object> spec) {
        return new ScenePatch(Op.UPSERT, layerId, kind, null, name, summary, spec);
    }

    public static ScenePatch patch(String id, String name, String summary, Map<String, Object> specPatch) {
        return new ScenePatch(Op.PATCH, id, null, null, name, summary, specPatch);
    }

    public static ScenePatch remove(String id) {
        return new ScenePatch(Op.REMOVE, id, null, null, null, null, null);
    }

    public static ScenePatch clearAll() {
        return new ScenePatch(Op.CLEAR, null, null, null, null, null, null);
    }

    public static ScenePatch clearLayer(String layerId) {
        return new ScenePatch(Op.CLEAR, null, null, layerId, null, null, null);
    }
}
