package com.learning.ai.tool;

import com.learning.ai.model.MapAction;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * GeoAI Agent 原子工具集（每请求创建一个新实例，天然线程安全，不用 ThreadLocal）。
 *
 * 核心架构思想（来自“确定性闸门”原则）：
 * 1. 大模型负责决策“调哪些工具、按什么顺序、传什么参数”；
 * 2. Java 工具负责参数边界硬校验、真实数学计算（如 Haversine 测距）以及构造标准 GeoJSON；
 * 3. 前端 Cesium 只负责执行收集到的 actions 动作队列。
 *
 * 这样既释放了大模型的灵活性（一句话可触发多步操作），又保证了输出数据结构 100% 可控。
 */
public class GeoAgentTools {

    private static final double EARTH_RADIUS_KM = 6371.0088;

    private final List<MapAction> actions = new ArrayList<>();

    public List<MapAction> getActions() {
        return List.copyOf(actions);
    }

    @Tool(description = "将地图相机飞行到指定经纬度（WGS84），可同时在目的地添加标注点")
    public String flyTo(
            @ToolParam(description = "经度，范围 -180 到 180") double lng,
            @ToolParam(description = "纬度，范围 -90 到 90") double lat,
            @ToolParam(description = "相机高度（米），看城市建议 50000，看景点建议 2500，看跨城连线建议 1500000") double height,
            @ToolParam(description = "目的地标注名称，不需要打点可传空字符串") String label,
            @ToolParam(description = "颜色英文名，如 red、cyan、yellow、orange、lime") String color
    ) {
        String err = validateCoord(lng, lat);
        if (err != null) {
            return err;
        }
        double safeHeight = (height > 0 && height <= 20_000_000) ? height : 50_000;
        String safeLabel = (label == null || label.isBlank()) ? null : label.trim();
        String safeColor = (color == null || color.isBlank()) ? "red" : color.trim();

        actions.add(new MapAction("FLY_TO", lng, lat, safeHeight, safeLabel, safeColor, null, null));
        return "已记录飞行指令：" + (safeLabel != null ? safeLabel : "") + "(" + lng + ", " + lat + ")，高度 " + safeHeight + " 米。";
    }

    @Tool(description = "在地图指定经纬度（WGS84）添加一个点标注（不强制大幅拉近镜头）")
    public String addMarker(
            @ToolParam(description = "经度，范围 -180 到 180") double lng,
            @ToolParam(description = "纬度，范围 -90 到 90") double lat,
            @ToolParam(description = "标注点名称") String label,
            @ToolParam(description = "颜色英文名，如 red、cyan、yellow、orange、lime") String color
    ) {
        String err = validateCoord(lng, lat);
        if (err != null) {
            return err;
        }
        String safeLabel = (label == null || label.isBlank()) ? "标注点" : label.trim();
        String safeColor = (color == null || color.isBlank()) ? "yellow" : color.trim();

        actions.add(new MapAction("ADD_MARKER", lng, lat, null, safeLabel, safeColor, null, null));
        return "已记录标注点指令：" + safeLabel + "(" + lng + ", " + lat + ")，颜色 " + safeColor + "。";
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
        String err1 = validateCoord(startLng, startLat);
        if (err1 != null) {
            return "起点参数无效：" + err1;
        }
        String err2 = validateCoord(endLng, endLat);
        if (err2 != null) {
            return "终点参数无效：" + err2;
        }

        String safeLabel = (label == null || label.isBlank()) ? "连线" : label.trim();
        String safeColor = (color == null || color.isBlank()) ? "cyan" : color.trim();

        // 由确定性的 Java 代码构造标准 RFC 7946 GeoJSON，不让模型手拼嵌套 JSON
        Map<String, Object> geometry = new LinkedHashMap<>();
        geometry.put("type", "LineString");
        geometry.put("coordinates", List.of(
                List.of(startLng, startLat),
                List.of(endLng, endLat)
        ));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("name", safeLabel);
        properties.put("color", safeColor);

        Map<String, Object> feature = new LinkedHashMap<>();
        feature.put("type", "Feature");
        feature.put("geometry", geometry);
        feature.put("properties", properties);

        actions.add(new MapAction("ADD_GEOJSON", null, null, null, safeLabel, safeColor, null, feature));
        return "已记录画线指令（GeoJSON LineString）：" + safeLabel
                + "，从 (" + startLng + ", " + startLat + ") 到 (" + endLng + ", " + endLat + ")。";
    }

    @Tool(description = "使用 Haversine 球面公式精确计算两个经纬度点之间的直线距离（公里）。涉及距离计算时必须调用此工具，不要心算猜测。")
    public String calculateDistanceKm(
            @ToolParam(description = "点1经度") double lng1,
            @ToolParam(description = "点1纬度") double lat1,
            @ToolParam(description = "点2经度") double lng2,
            @ToolParam(description = "点2纬度") double lat2
    ) {
        String err1 = validateCoord(lng1, lat1);
        if (err1 != null) {
            return "点1参数无效：" + err1;
        }
        String err2 = validateCoord(lng2, lat2);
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

    @Tool(description = "清空地图上所有已绘制的标注点和 GeoJSON 图形")
    public String clearMarkers() {
        actions.add(new MapAction("CLEAR_MARKERS", null, null, null, null, null, null, null));
        return "已记录清空标注指令。";
    }

    @Tool(description = "将地图相机复位到默认中国全图视角")
    public String resetView() {
        actions.add(new MapAction("RESET_VIEW", null, null, null, null, null, null, null));
        return "已记录复位视角指令。";
    }

    private String validateCoord(double lng, double lat) {
        if (Double.isNaN(lng) || Double.isNaN(lat) || lng < -180 || lng > 180 || lat < -90 || lat > 90) {
            return "经纬度超出合法范围（经度需在 -180~180，纬度需在 -90~90），当前值: (" + lng + ", " + lat + ")";
        }
        return null;
    }
}
