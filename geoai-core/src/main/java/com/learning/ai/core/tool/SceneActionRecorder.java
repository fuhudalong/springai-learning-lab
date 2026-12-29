package com.learning.ai.core.tool;

import com.learning.ai.core.model.MapAction;
import com.learning.ai.core.scene.SceneState;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 地图动作记录器（每请求创建一个实例，统一管理 SceneState 同步与消费式动作派发）。
 *
 * <p>被 {@link EntityPlotTools} 与 {@link GlobeControlTools} 共享，
 * 同时作为 {@code drainPendingActions()} / {@code getActions()} 提供给 {@code AgentLoop}。</p>
 */
public class SceneActionRecorder {

    private final SceneState sceneState;
    private final List<MapAction> actions = new ArrayList<>();
    private int drainedIndex = 0;

    public SceneActionRecorder(SceneState sceneState) {
        this.sceneState = (sceneState != null) ? sceneState : SceneState.empty();
    }

    public SceneState sceneState() {
        return sceneState;
    }

    public void record(MapAction action) {
        actions.add(action);
        sceneState.apply(action);
    }

    public List<MapAction> getActions() {
        return List.copyOf(actions);
    }

    /**
     * 消费式取出自上次调用以来新增的地图动作（游标前进，防止父子智能体重复推送/落库）。
     */
    public List<MapAction> drainPendingActions() {
        if (drainedIndex >= actions.size()) {
            return List.of();
        }
        List<MapAction> pending = List.copyOf(actions.subList(drainedIndex, actions.size()));
        drainedIndex = actions.size();
        return pending;
    }

    public String nextId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    public String validateCoord(double lng, double lat) {
        if (Double.isNaN(lng) || Double.isNaN(lat) || lng < -180 || lng > 180 || lat < -90 || lat > 90) {
            return "经纬度超出合法范围（经度需在 -180~180，纬度需在 -90~90），当前值: (" + lng + ", " + lat + ")";
        }
        return null;
    }
}
