package com.learning.ai.core.tool;

import com.learning.ai.core.model.MapAction;
import com.learning.ai.core.scene.SceneState;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * GeoAI Agent 原子工具集（每请求创建一个新实例，并持有当前会话的 SceneState 副本）。
 *
 * 相比旧版的核心升级：
 * - 每个标绘点/线/面都会分配唯一 entityId（如 m-a1b2 / g-c3d4）；
 * - 新增 getScene / updateEntity / removeEntity 三个工具，让 AI 真正“知道地球上有什么”并支持精确修改与单删！
 */
public class GeoAgentTools {

    private static final double EARTH_RADIUS_KM = 6371.0088;
    private static final Set<String> SUPPORTED_BASEMAPS = Set.of(
            "default",
            "amap_satellite",
            "amap_road",
            "osm",
            "carto_dark",
            "arcgis_satellite",
            "tianditu",
            "custom"
    );

    private final SceneState sceneState;
    private final List<MapAction> actions = new ArrayList<>();
    private int drainedIndex = 0;

    public GeoAgentTools(SceneState sceneState) {
        this.sceneState = (sceneState != null) ? sceneState : SceneState.empty();
    }

    public List<MapAction> getActions() {
        return List.copyOf(actions);
    }

    /**
     * 消费式取出自上次调用以来新增的地图动作。
     * 供 AgentLoop 每跑完 1 个工具立即推送前端并落库；父子智能体共享同一份 GeoAgentTools 时，
     * 子智能体已实时取走并派发的动作不会在父层被重复推送，彻底消灭工具名特判。
     */
    public List<MapAction> drainPendingActions() {
        if (drainedIndex >= actions.size()) {
            return List.of();
        }
        List<MapAction> pending = List.copyOf(actions.subList(drainedIndex, actions.size()));
        drainedIndex = actions.size();
        return pending;
    }

    @Tool(description = "查看当前三维地球上已有的全部标绘实体（含 entityId、名称、颜色、坐标）、底图风格与环境氛围。修改或删除已有图形前应先调用此工具获取 entityId。")
    public String getScene() {
        return sceneState.toSummaryText();
    }

    @Tool(description = "按 entityId 修改已有标绘实体的颜色或名称（例如“把刚才那条线改成红色”）")
    public String updateEntity(
            @ToolParam(description = "要修改的实体 entityId，可通过 getScene 获取") String entityId,
            @ToolParam(description = "新的颜色英文名，如 red、cyan、yellow、orange、lime；不改则传空字符串") String newColor,
            @ToolParam(description = "新的名称标签；不改则传空字符串") String newLabel
    ) {
        if (entityId == null || entityId.isBlank() || !sceneState.hasEntity(entityId.trim())) {
            return "未找到 entityId=" + entityId + "，请先调用 getScene() 查看当前存在的实体 ID。";
        }
        String id = entityId.trim();
        String safeColor = (newColor == null || newColor.isBlank()) ? null : newColor.trim();
        String safeLabel = (newLabel == null || newLabel.isBlank()) ? null : newLabel.trim();
        if (safeColor == null && safeLabel == null) {
            return "未指定需要修改的新颜色或新名称。";
        }

        MapAction action = new MapAction("UPDATE_ENTITY", id, null, null, null, safeLabel, safeColor, null, null);
        recordAction(action);
        return "已更新实体 " + id + "（newColor=" + safeColor + ", newLabel=" + safeLabel + "）。";
    }

    @Tool(description = "按 entityId 删除地图上的单个标绘实体（不影响其他图形）")
    public String removeEntity(
            @ToolParam(description = "要删除的实体 entityId，可通过 getScene 获取") String entityId
    ) {
        if (entityId == null || entityId.isBlank() || !sceneState.hasEntity(entityId.trim())) {
            return "未找到 entityId=" + entityId + "，请先调用 getScene() 查看当前存在的实体 ID。";
        }
        String id = entityId.trim();
        recordAction(new MapAction("REMOVE_ENTITY", id, null, null, null, null, null, null, null));
        return "已删除实体 " + id + "。";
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
        String entityId = (safeLabel != null) ? nextId("m") : null;

        recordAction(new MapAction("FLY_TO", entityId, lng, lat, safeHeight, safeLabel, safeColor, null, null));
        return "已记录飞行指令：" + (safeLabel != null ? safeLabel + " (entityId=" + entityId + ") " : "")
                + "(" + lng + ", " + lat + ")，高度 " + safeHeight + " 米。";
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
        String entityId = nextId("m");

        recordAction(new MapAction("ADD_MARKER", entityId, lng, lat, null, safeLabel, safeColor, null, null));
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
        String entityId = nextId("g");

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

        recordAction(new MapAction("ADD_GEOJSON", entityId, null, null, null, safeLabel, safeColor, feature, null));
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
            String err = validateCoord(lng, lat);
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
        String entityId = nextId("g");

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

        recordAction(new MapAction("ADD_GEOJSON", entityId, null, null, null, safeLabel, safeColor, feature, null));
        return "已记录多边形绘制指令：" + safeLabel + " (entityId=" + entityId + ")，共 " + coordinates.size() + " 个顶点。";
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

    @Tool(description = """
            切换三维地球的底图瓦片数据源（包括内置底图和自定义 XYZ 瓦片服务 URL）。
            provider 可选值：
            - default / amap_satellite：高德卫星影像 + 中文路网注记（免 Key 极速）
            - amap_road：高德电子街道地图（白底中文路网）
            - osm：OpenStreetMap 全球开源地图（标准 WGS84 无偏移）
            - carto_dark：CartoDB Dark Matter 暗黑极客矢量底图（标准 WGS84 无偏移）
            - arcgis_satellite：Esri World Imagery 全球高清卫星影像（标准 WGS84 无偏移）
            - tianditu：天地图官方影像（标准 CGCS2000/WGS84）
            - custom：加载自定义 XYZ 瓦片 URL（此时 customTileUrl 必须传合法的 http/https 模板地址，且包含 {z}、{x}、{y}）
            """)
    public String switchBasemap(
            @ToolParam(description = "底图源标识：default、amap_satellite、amap_road、osm、carto_dark、arcgis_satellite、tianditu、custom") String provider,
            @ToolParam(description = "仅当 provider=custom 时必填，例如 https://tile.openstreetmap.org/{z}/{x}/{y}.png；非 custom 时传空字符串") String customTileUrl
    ) {
        String safeProvider = (provider == null || provider.isBlank()) ? "default" : provider.trim().toLowerCase();
        if (!SUPPORTED_BASEMAPS.contains(safeProvider)) {
            return "不支持的底图类型 provider=" + safeProvider + "，可选值为：" + SUPPORTED_BASEMAPS;
        }

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("provider", safeProvider);

        if ("custom".equals(safeProvider)) {
            if (customTileUrl == null || customTileUrl.isBlank()) {
                return "provider=custom 时，customTileUrl 不能为空，请提供包含 {z}/{x}/{y} 的 http(s) 瓦片模板地址。";
            }
            String url = customTileUrl.trim();
            if (!(url.startsWith("http://") || url.startsWith("https://"))) {
                return "自定义底图 URL 必须以 http:// 或 https:// 开头。";
            }
            if (!url.contains("{z}") || !url.contains("{x}") || !url.contains("{y}")) {
                return "自定义底图 URL 必须是标准 XYZ 模板，需同时包含 {z}、{x}、{y} 占位符，当前值：" + url;
            }
            spec.put("customUrl", url);
        }

        recordAction(new MapAction("SWITCH_BASEMAP", null, null, null, null, safeProvider, null, null, spec));
        return "已切换地球底图源：" + spec;
    }

    @Tool(description = "动态调整底图配图风格与滤镜（亮度/对比度/饱和度/色相/伽马）。theme 可选 default、dark、night、blueprint、vintage")
    public String updateBasemapStyle(
            @ToolParam(description = "主题预设：default(默认)、dark(暗黑指挥)、night(深夜冷色)、blueprint(蓝图风)、vintage(复古胶片)") String theme,
            @ToolParam(description = "亮度倍率 0.2~2.5，传 0 表示使用主题默认值") double brightness,
            @ToolParam(description = "对比度倍率 0.5~2.5，传 0 表示使用主题默认值") double contrast,
            @ToolParam(description = "饱和度倍率 0~2.5，传负数表示使用主题默认值") double saturation,
            @ToolParam(description = "色相偏移 -3.14~3.14，传 0 表示不偏移") double hue,
            @ToolParam(description = "伽马值 0.3~2.5，传 0 表示使用主题默认值") double gamma
    ) {
        String safeTheme = (theme == null || theme.isBlank()) ? "default" : theme.trim().toLowerCase();
        Map<String, Object> style = new LinkedHashMap<>();
        style.put("theme", safeTheme);
        if (brightness > 0) style.put("brightness", clamp(brightness, 0.2, 2.5));
        if (contrast > 0) style.put("contrast", clamp(contrast, 0.5, 2.5));
        if (saturation >= 0) style.put("saturation", clamp(saturation, 0.0, 2.5));
        if (hue != 0) style.put("hue", clamp(hue, -3.14, 3.14));
        if (gamma > 0) style.put("gamma", clamp(gamma, 0.3, 2.5));

        recordAction(new MapAction("UPDATE_STYLE", null, null, null, null, safeTheme, null, null, style));
        return "已记录底图配图风格更新指令：theme=" + safeTheme + "，参数=" + style;
    }

    @Tool(description = "动态切换三维地球的环境光照、雾效与大气层（营造黎明/正午/黄昏/午夜等氛围）")
    public String setEnvironment(
            @ToolParam(description = "时段：dawn(黎明)、noon(正午)、dusk(黄昏)、midnight(午夜)") String timeOfDay,
            @ToolParam(description = "是否开启地球太阳光照阴影") boolean enableLighting,
            @ToolParam(description = "是否开启大气雾效") boolean enableFog,
            @ToolParam(description = "是否显示天空大气层光晕") boolean skyAtmosphere
    ) {
        String safeTime = (timeOfDay == null || timeOfDay.isBlank()) ? "noon" : timeOfDay.trim().toLowerCase();
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("timeOfDay", safeTime);
        env.put("enableLighting", enableLighting);
        env.put("enableFog", enableFog);
        env.put("skyAtmosphere", skyAtmosphere);

        recordAction(new MapAction("SET_ENVIRONMENT", null, null, null, null, safeTime, null, null, env));
        return "已记录环境氛围更新指令：" + env;
    }

    @Tool(description = "清空地图上所有已绘制的标注点和 GeoJSON 图形")
    public String clearMarkers() {
        recordAction(new MapAction("CLEAR_MARKERS", null, null, null, null, null, null, null, null));
        return "已记录清空标注指令。";
    }

    @Tool(description = "将地图相机复位到默认中国全图视角")
    public String resetView() {
        recordAction(new MapAction("RESET_VIEW", null, null, null, null, null, null, null, null));
        return "已记录复位视角指令。";
    }

    private void recordAction(MapAction action) {
        actions.add(action);
        sceneState.apply(action);
    }

    private String nextId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    private double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private String validateCoord(double lng, double lat) {
        if (Double.isNaN(lng) || Double.isNaN(lat) || lng < -180 || lng > 180 || lat < -90 || lat > 90) {
            return "经纬度超出合法范围（经度需在 -180~180，纬度需在 -90~90），当前值: (" + lng + ", " + lat + ")";
        }
        return null;
    }
}
