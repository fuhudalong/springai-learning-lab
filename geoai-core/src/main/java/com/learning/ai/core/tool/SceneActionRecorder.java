package com.learning.ai.core.tool;

import com.learning.ai.core.scene.ScenePatch;
import com.learning.ai.core.scene.SceneState;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 场景变更记录器（每请求创建一个实例，统一管理 SceneState 同步与消费式 ScenePatch 派发）。
 */
public class SceneActionRecorder {

    private final SceneState sceneState;
    private final List<ScenePatch> patches = new ArrayList<>();
    private int drainedIndex = 0;

    public SceneActionRecorder(SceneState sceneState) {
        this.sceneState = (sceneState != null) ? sceneState : SceneState.empty();
    }

    public SceneState sceneState() {
        return sceneState;
    }

    public void record(ScenePatch patch) {
        patches.add(patch);
        sceneState.apply(patch);
    }

    public List<ScenePatch> getPatches() {
        return List.copyOf(patches);
    }

    /**
     * 消费式取出自上次调用以来新增的场景变更（游标前进，防止父子智能体重复落库/推送）。
     */
    public List<ScenePatch> drainPendingPatches() {
        if (drainedIndex >= patches.size()) {
            return List.of();
        }
        List<ScenePatch> pending = List.copyOf(patches.subList(drainedIndex, patches.size()));
        drainedIndex = patches.size();
        return pending;
    }

    public String nextId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    public String resolveLayerId(String rawLayerId, String fallbackLayerId) {
        if (rawLayerId == null || rawLayerId.isBlank()) {
            return fallbackLayerId;
        }
        String trimmed = rawLayerId.trim();
        return trimmed.startsWith("$") ? fallbackLayerId : trimmed;
    }

    public String validateCoord(double lng, double lat) {
        if (Double.isNaN(lng) || Double.isNaN(lat) || lng < -180 || lng > 180 || lat < -90 || lat > 90) {
            return "经纬度超出合法范围（经度需在 -180~180，纬度需在 -90~90），当前值: (" + lng + ", " + lat + ")";
        }
        return null;
    }
}
