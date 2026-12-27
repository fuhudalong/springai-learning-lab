package com.learning.ai.core.scene;

import com.learning.ai.core.model.MapAction;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 后端地图场景唯一真相（Event Sourcing 事件溯源投影）。
 *
 * 核心设计思想：
 * - 不在每条数据库记录里存冗余的整张地图大快照；
 * - 只要按 seq 顺序重放 agent_history 里的 MAP_ACTION，就能 100% 确定性地算出任意时刻的 SceneState；
 * - 既可供 AI 通过 getScene() 看见当前地球上有哪些 entityId，也可生成最小 replayActions 供前端刷新/撤回重建地球。
 */
public class SceneState {

    public static final class SceneEntity {
        private final String entityId;
        private final String kind; // MARKER | GEOJSON
        private Double lng;
        private Double lat;
        private String label;
        private String color;
        private Map<String, Object> geojson;

        public SceneEntity(
                String entityId,
                String kind,
                Double lng,
                Double lat,
                String label,
                String color,
                Map<String, Object> geojson
        ) {
            this.entityId = entityId;
            this.kind = kind;
            this.lng = lng;
            this.lat = lat;
            this.label = label;
            this.color = color;
            this.geojson = geojson;
        }

        public String getEntityId() { return entityId; }
        public String getKind() { return kind; }
        public Double getLng() { return lng; }
        public Double getLat() { return lat; }
        public String getLabel() { return label; }
        public String getColor() { return color; }
        public Map<String, Object> getGeojson() { return geojson; }
        public void setLabel(String label) { this.label = label; }
        public void setColor(String color) { this.color = color; }
    }

    public record CameraView(double lng, double lat, double height) {
    }

    private final Map<String, SceneEntity> entities = new LinkedHashMap<>();
    private Map<String, Object> basemapSource;
    private Map<String, Object> basemapStyle;
    private Map<String, Object> environment;
    private CameraView camera;

    public static SceneState empty() {
        return new SceneState();
    }

    /**
     * 从有序 MapAction 事件流确定性重放出完整 SceneState。
     */
    public static SceneState replay(List<MapAction> actions) {
        SceneState state = new SceneState();
        if (actions != null) {
            for (MapAction action : actions) {
                state.apply(action);
            }
        }
        return state;
    }

    public void apply(MapAction a) {
        if (a == null || a.action() == null) {
            return;
        }
        switch (a.action()) {
            case "FLY_TO" -> {
                if (a.lng() != null && a.lat() != null) {
                    this.camera = new CameraView(a.lng(), a.lat(), a.height() != null ? a.height() : 50_000);
                    if (a.label() != null && !a.label().isBlank() && a.entityId() != null) {
                        entities.put(a.entityId(), new SceneEntity(
                                a.entityId(), "MARKER", a.lng(), a.lat(), a.label(),
                                a.color() != null ? a.color() : "red", null
                        ));
                    }
                }
            }
            case "ADD_MARKER" -> {
                if (a.lng() != null && a.lat() != null && a.entityId() != null) {
                    entities.put(a.entityId(), new SceneEntity(
                            a.entityId(), "MARKER", a.lng(), a.lat(),
                            a.label() != null ? a.label() : "标注点",
                            a.color() != null ? a.color() : "yellow",
                            null
                    ));
                }
            }
            case "ADD_GEOJSON" -> {
                if (a.geojson() != null && a.entityId() != null) {
                    entities.put(a.entityId(), new SceneEntity(
                            a.entityId(), "GEOJSON", null, null,
                            a.label() != null ? a.label() : "矢量图形",
                            a.color() != null ? a.color() : "cyan",
                            a.geojson()
                    ));
                }
            }
            case "UPDATE_ENTITY" -> {
                if (a.entityId() != null && entities.containsKey(a.entityId())) {
                    SceneEntity existing = entities.get(a.entityId());
                    if (a.color() != null && !a.color().isBlank()) {
                        existing.setColor(a.color());
                    }
                    if (a.label() != null && !a.label().isBlank()) {
                        existing.setLabel(a.label());
                    }
                }
            }
            case "REMOVE_ENTITY" -> {
                if (a.entityId() != null) {
                    entities.remove(a.entityId());
                }
            }
            case "SWITCH_BASEMAP" -> {
                if (a.style() != null) {
                    this.basemapSource = new LinkedHashMap<>(a.style());
                }
            }
            case "UPDATE_STYLE" -> {
                if (a.style() != null) {
                    this.basemapStyle = new LinkedHashMap<>(a.style());
                }
            }
            case "SET_ENVIRONMENT" -> {
                if (a.style() != null) {
                    this.environment = new LinkedHashMap<>(a.style());
                }
            }
            case "CLEAR_MARKERS" -> entities.clear();
            case "RESET_VIEW" -> this.camera = null;
            default -> {
                // 忽略未知动作
            }
        }
    }

    public boolean hasEntity(String entityId) {
        return entityId != null && entities.containsKey(entityId);
    }

    public SceneEntity getEntity(String entityId) {
        return entityId != null ? entities.get(entityId) : null;
    }

    public Map<String, SceneEntity> getEntities() {
        return Map.copyOf(entities);
    }

    public Map<String, Object> getBasemapSource() {
        return basemapSource;
    }

    public Map<String, Object> getBasemapStyle() {
        return basemapStyle;
    }

    public Map<String, Object> getEnvironment() {
        return environment;
    }

    public CameraView getCamera() {
        return camera;
    }

    /**
     * 生成给前端 Cesium 从零重建地球用的最小动作列表（用于页面刷新、切换会话、撤回回放）。
     */
    public List<MapAction> toReplayActions() {
        List<MapAction> replay = new ArrayList<>();
        replay.add(new MapAction("CLEAR_MARKERS", null, null, null, null, null, null, null, null));

        // 先恢复底图瓦片源，再叠加滤镜（因为切换瓦片图层会新建 ImageryLayer）
        if (basemapSource != null) {
            replay.add(new MapAction("SWITCH_BASEMAP", null, null, null, null, null, null, null, basemapSource));
        } else {
            replay.add(new MapAction("SWITCH_BASEMAP", null, null, null, null, "default", null, null, Map.of("provider", "default")));
        }

        if (basemapStyle != null) {
            replay.add(new MapAction("UPDATE_STYLE", null, null, null, null, null, null, null, basemapStyle));
        } else {
            replay.add(new MapAction("UPDATE_STYLE", null, null, null, null, "default", null, null, Map.of("theme", "default")));
        }

        if (environment != null) {
            replay.add(new MapAction("SET_ENVIRONMENT", null, null, null, null, null, null, null, environment));
        } else {
            replay.add(new MapAction("SET_ENVIRONMENT", null, null, null, null, "noon", null, null,
                    Map.of("timeOfDay", "noon", "enableLighting", false, "enableFog", true, "skyAtmosphere", true)));
        }

        for (SceneEntity e : entities.values()) {
            if ("MARKER".equals(e.getKind())) {
                replay.add(new MapAction("ADD_MARKER", e.getEntityId(), e.getLng(), e.getLat(), null, e.getLabel(), e.getColor(), null, null));
            } else if ("GEOJSON".equals(e.getKind())) {
                replay.add(new MapAction("ADD_GEOJSON", e.getEntityId(), null, null, null, e.getLabel(), e.getColor(), e.getGeojson(), null));
            }
        }

        if (camera != null) {
            replay.add(new MapAction("FLY_TO", null, camera.lng(), camera.lat(), camera.height(), null, null, null, null));
        } else {
            replay.add(new MapAction("RESET_VIEW", null, null, null, null, null, null, null, null));
        }
        return replay;
    }

    /**
     * 生成给大模型阅读的精简场景摘要（供 getScene 工具返回）。
     */
    public String toSummaryText() {
        StringBuilder sb = new StringBuilder();
        sb.append("当前地球场景实体数：").append(entities.size()).append("\n");
        for (SceneEntity e : entities.values()) {
            sb.append("- entityId=").append(e.getEntityId())
                    .append(" | type=").append(e.getKind())
                    .append(" | label=").append(e.getLabel())
                    .append(" | color=").append(e.getColor());
            if (e.getLng() != null && e.getLat() != null) {
                sb.append(" | coord=(").append(e.getLng()).append(", ").append(e.getLat()).append(")");
            }
            sb.append("\n");
        }
        if (basemapSource != null) {
            sb.append("当前底图源：").append(basemapSource).append("\n");
        }
        if (basemapStyle != null) {
            sb.append("当前底图风格：").append(basemapStyle).append("\n");
        }
        if (environment != null) {
            sb.append("当前环境氛围：").append(environment).append("\n");
        }
        if (camera != null) {
            sb.append("当前镜头：(").append(camera.lng()).append(", ").append(camera.lat())
                    .append(")，高度 ").append(camera.height()).append(" 米\n");
        }
        return sb.toString().trim();
    }
}
