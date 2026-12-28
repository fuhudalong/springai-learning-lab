package com.learning.ai.core.tool;

import com.learning.ai.core.model.MapAction;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 地图实体标绘与测距工具集（拆自原 GeoAgentTools，专注点/线/面、查改删与球面测距）。
 */
public class EntityPlotTools {

    private static final double EARTH_RADIUS_KM = 6371.0088;

    private final SceneActionRecorder recorder;

    public EntityPlotTools(SceneActionRecorder recorder) {
        this.recorder = recorder;
    }

    @Tool(description = "查看当前三维地球上已有的全部标绘实体（含 entityId、名称、颜色、坐标）、底图风格与环境氛围。")
    public String getScene() {
        return recorder.sceneState().toSummaryText();
    }

    @Tool(description = "在地图指定经纬度（WGS84）添加一个点标注（不强制大幅拉近镜头）")
    public String addMarker(
            @ToolParam(description = "经度，范围 -180 到 180") double lng,
            @ToolParam(description = "纬度，范围 -90 到 90") double lat,
            @ToolParam(description = "标注点名称") String label,
            @ToolParam(description = "颜色英文名，如 red、cyan、yellow、orange、lime") String color
    ) {
        String err = recorder.validateCoord(lng, lat);
        if (err != null) {
            return err;
        }
        String safeLabel = (label == null || label.isBlank()) ? "标注点" : label.trim();
        String safeColor = (color == null || color.isBlank()) ? "yellow" : color.trim();
        String entityId = recorder.nextId("m");

        recorder.record(new MapAction("ADD_MARKER", entityId, lng, lat, null, safeLabel, safeColor, null, null));
        return "已记录标注点指令：" + safeLabel + " (entityId=" + entityId + ", " + lng + ", " + lat + ")，颜色 " + safeColor + "。";
    }

    @Tool(description = "在两点之间绘制一条折线连线（底层生成标准 GeoJSON LineString）")
    public String drawLine(
            @ToolParam(description = "起点经度，范围 -180 到 180") double startLng,
            @ToolParam(description = "起点纬度，范围 -90 到 90") double startLat,
            @ToolParam(description = "终点经度，范围 -180 到 180") double endLng,
            @ToolParam(description = "终点纬度，范围 -90 到 90") double endLat,
            @ToolParam(description = "连线名称或说明") String label,
            @ToolParam(description = "线条颜色英文名，如 cyan、red、yellow、orange、lime") String color
    ) {
        String err1 = recorder.validateCoord(startLng, startLat);
        if (err1 != null) {
            return "起点参数无效：" + err1;
        }
        String err2 = recorder.validateCoord(endLng, endLat);
        if (err2 != null) {
            return "终点参数无效：" + err2;
        }

        String safeLabel = (label == null || label.isBlank()) ? "连线" : label.trim();
        String safeColor = (color == null || color.isBlank()) ? "cyan" : color.trim();
        String entityId = recorder.nextId("g");

        Map<String, Object> geometry = new LinkedHashMap<>();
        geometry.put("type", "LineString");
        geometry.put("coordinates", List.of(
                List.of(startLng, startLat),
                List.of(endLng, endLat)
        ));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("entityId", entityId);
        properties.put("name", safeLabel);
        properties.put("color", safeColor);

        Map<String, Object> feature = new LinkedHashMap<>();
        feature.put("type", "Feature");
        feature.put("geometry", geometry);
        feature.put("properties", properties);

        recorder.record(new MapAction("ADD_GEOJSON", entityId, null, null, null, safeLabel, safeColor, feature, null));
        return "已记录画线指令：" + safeLabel + " (entityId=" + entityId + ")，从 ("
                + startLng + ", " + startLat + ") 到 (" + endLng + ", " + endLat + ")。";
    }

    @Tool(description = "在地图上绘制一个多边形区域（底层生成标准 GeoJSON Polygon），适合圈定城市/湖泊/警戒区")
    public String drawPolygon(
            @ToolParam(description = "顶点经纬度数组，至少 3 个点，每个元素为 [lng, lat]，无需重复首尾点") List<List<Double>> coordinates,
            @ToolParam(description = "区域名称") String label,
            @ToolParam(description = "区域颜色英文名，如 cyan、red、yellow、orange、lime") String color
    ) {
        if (coordinates == null || coordinates.size() < 3) {
            return "多边形参数无效：至少需要 3 个 [lng, lat] 顶点。";
        }
        List<List<Double>> ring = new ArrayList<>();
        for (List<Double> pt : coordinates) {
            if (pt == null || pt.size() < 2) {
                return "多边形参数无效：每个顶点必须包含 [lng, lat]。";
            }
            double lng = pt.get(0);
            double lat = pt.get(1);
            String err = recorder.validateCoord(lng, lat);
            if (err != null) {
                return "多边形顶点无效：" + err;
            }
            ring.add(List.of(lng, lat));
        }
        List<Double> first = ring.get(0);
        List<Double> last = ring.get(ring.size() - 1);
        if (!first.get(0).equals(last.get(0)) || !first.get(1).equals(last.get(1))) {
            ring.add(List.of(first.get(0), first.get(1)));
        }

        String safeLabel = (label == null || label.isBlank()) ? "区域" : label.trim();
        String safeColor = (color == null || color.isBlank()) ? "cyan" : color.trim();
        String entityId = recorder.nextId("g");

        Map<String, Object> geometry = new LinkedHashMap<>();
        geometry.put("type", "Polygon");
        geometry.put("coordinates", List.of(ring));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("entityId", entityId);
        properties.put("name", safeLabel);
        properties.put("color", safeColor);

        Map<String, Object> feature = new LinkedHashMap<>();
        feature.put("type", "Feature");
        feature.put("geometry", geometry);
        feature.put("properties", properties);

        recorder.record(new MapAction("ADD_GEOJSON", entityId, null, null, null, safeLabel, safeColor, feature, null));
        return "已记录多边形绘制指令：" + safeLabel + " (entityId=" + entityId + ")，共 " + coordinates.size() + " 个顶点。";
    }

    @Tool(description = "按 entityId 修改已有标绘实体的颜色或名称")
    public String updateEntity(
            @ToolParam(description = "要修改的实体 entityId，可通过场景摘要或 getScene 获取") String entityId,
            @ToolParam(description = "新的颜色英文名，如 red、cyan、yellow、orange、lime；不改传空字符串") String newColor,
            @ToolParam(description = "新的名称标签；不改传空字符串") String newLabel
    ) {
        if (entityId == null || entityId.isBlank() || !recorder.sceneState().hasEntity(entityId.trim())) {
            return "未找到 entityId=" + entityId + "，请先调用 getScene() 查看当前存在的实体 ID。";
        }
        String id = entityId.trim();
        String safeColor = (newColor == null || newColor.isBlank()) ? null : newColor.trim();
        String safeLabel = (newLabel == null || newLabel.isBlank()) ? null : newLabel.trim();
        if (safeColor == null && safeLabel == null) {
            return "未指定需要修改的新颜色或新名称。";
        }

        recorder.record(new MapAction("UPDATE_ENTITY", id, null, null, null, safeLabel, safeColor, null, null));
        return "已更新实体 " + id + "（newColor=" + safeColor + ", newLabel=" + safeLabel + "）。";
    }

    @Tool(description = "按 entityId 删除地图上的单个标绘实体（不影响其他图形）")
    public String removeEntity(
            @ToolParam(description = "要删除的实体 entityId，可通过场景摘要或 getScene 获取") String entityId
    ) {
        if (entityId == null || entityId.isBlank() || !recorder.sceneState().hasEntity(entityId.trim())) {
            return "未找到 entityId=" + entityId + "，请先调用 getScene() 查看当前存在的实体 ID。";
        }
        String id = entityId.trim();
        recorder.record(new MapAction("REMOVE_ENTITY", id, null, null, null, null, null, null, null));
        return "已删除实体 " + id + "。";
    }

    @Tool(description = "清空地图上所有已绘制的标注点和 GeoJSON 图形")
    public String clearMarkers() {
        recorder.record(new MapAction("CLEAR_MARKERS", null, null, null, null, null, null, null, null));
        return "已记录清空标注指令。";
    }

    @Tool(description = "使用 Haversine 球面公式精确计算两个经纬度点之间的直线距离（公里）。")
    public String calculateDistanceKm(
            @ToolParam(description = "点1经度") double lng1,
            @ToolParam(description = "点1纬度") double lat1,
            @ToolParam(description = "点2经度") double lng2,
            @ToolParam(description = "点2纬度") double lat2
    ) {
        String err1 = recorder.validateCoord(lng1, lat1);
        if (err1 != null) {
            return "点1参数无效：" + err1;
        }
        String err2 = recorder.validateCoord(lng2, lat2);
        if (err2 != null) {
            return "点2参数无效：" + err2;
        }

        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        double km = EARTH_RADIUS_KM * c;

        return String.format("两点间球面直线距离约为 %.2f 公里（%.0f 米）。", km, km * 1000);
    }
}
