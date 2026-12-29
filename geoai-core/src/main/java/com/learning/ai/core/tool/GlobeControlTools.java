package com.learning.ai.core.tool;

import com.learning.ai.core.model.MapAction;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 地球镜头、底图与氛围控制工具集（拆自原 GeoAgentTools，专注视角飞行、换底图、滤镜风格与昼夜光照）。
 */
public class GlobeControlTools {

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

    private final SceneActionRecorder recorder;

    public GlobeControlTools(SceneActionRecorder recorder) {
        this.recorder = recorder;
    }

    @Tool(description = "将地图相机飞行到指定经纬度（WGS84），可同时在目的地添加标注点")
    public String flyTo(
            @ToolParam(description = "经度，范围 -180 到 180") double lng,
            @ToolParam(description = "纬度，范围 -90 到 90") double lat,
            @ToolParam(description = "相机高度（米），看城市建议 50000，看景点建议 2500，看跨城连线建议 1500000") double height,
            @ToolParam(description = "目的地标注名称，不需要打点可传空字符串") String label,
            @ToolParam(description = "颜色英文名，如 red、cyan、yellow、orange、lime") String color
    ) {
        String err = recorder.validateCoord(lng, lat);
        if (err != null) {
            return err;
        }
        double safeHeight = (height > 0 && height <= 20_000_000) ? height : 50_000;
        String safeLabel = (label == null || label.isBlank()) ? null : label.trim();
        String safeColor = (color == null || color.isBlank()) ? "red" : color.trim();
        String entityId = (safeLabel != null) ? recorder.nextId("m") : null;

        recorder.record(new MapAction("FLY_TO", entityId, lng, lat, safeHeight, safeLabel, safeColor, null, null));
        return "已记录飞行指令：" + (safeLabel != null ? safeLabel + " (entityId=" + entityId + ") " : "")
                + "(" + lng + ", " + lat + ")，高度 " + safeHeight + " 米。";
    }

    @Tool(description = "将地图相机复位到默认中国全图视角")
    public String resetView() {
        recorder.record(new MapAction("RESET_VIEW", null, null, null, null, null, null, null, null));
        return "已记录复位视角指令。";
    }

    @Tool(description = "切换三维地球的底图瓦片数据源。provider 可选 default/amap_satellite/amap_road/osm/carto_dark/arcgis_satellite/tianditu/custom（custom 需传含 {z}/{x}/{y} 的 http/https URL）。")
    public String switchBasemap(
            @ToolParam(description = "底图源标识：default、amap_satellite、amap_road、osm、carto_dark、arcgis_satellite、tianditu、custom") String provider,
            @ToolParam(description = "仅 provider=custom 时必填，包含 {z}/{x}/{y} 的 http(s) 模板地址；其他传空字符串") String customTileUrl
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

        recorder.record(new MapAction("SWITCH_BASEMAP", null, null, null, null, safeProvider, null, null, spec));
        return "已切换地球底图源：" + spec;
    }

    @Tool(description = "动态调整底图配图风格与滤镜（亮度/对比度/饱和度/色相/伽马）。theme 可选 default、dark、night、blueprint、vintage")
    public String updateBasemapStyle(
            @ToolParam(description = "主题预设：default、dark、night、blueprint、vintage") String theme,
            @ToolParam(description = "亮度倍率 0.2~2.5，传 0 用默认值") double brightness,
            @ToolParam(description = "对比度倍率 0.5~2.5，传 0 用默认值") double contrast,
            @ToolParam(description = "饱和度倍率 0~2.5，传负数用默认值") double saturation,
            @ToolParam(description = "色相偏移 -3.14~3.14，传 0 不偏移") double hue,
            @ToolParam(description = "伽马值 0.3~2.5，传 0 用默认值") double gamma
    ) {
        String safeTheme = (theme == null || theme.isBlank()) ? "default" : theme.trim().toLowerCase();
        Map<String, Object> style = new LinkedHashMap<>();
        style.put("theme", safeTheme);
        if (brightness > 0) style.put("brightness", clamp(brightness, 0.2, 2.5));
        if (contrast > 0) style.put("contrast", clamp(contrast, 0.5, 2.5));
        if (saturation >= 0) style.put("saturation", clamp(saturation, 0.0, 2.5));
        if (hue != 0) style.put("hue", clamp(hue, -3.14, 3.14));
        if (gamma > 0) style.put("gamma", clamp(gamma, 0.3, 2.5));

        recorder.record(new MapAction("UPDATE_STYLE", null, null, null, null, safeTheme, null, null, style));
        return "已记录底图配图风格更新指令：theme=" + safeTheme + "，参数=" + style;
    }

    @Tool(description = "动态切换三维地球的环境光照、雾效与大气层（dawn/noon/dusk/midnight）")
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

        recorder.record(new MapAction("SET_ENVIRONMENT", null, null, null, null, safeTime, null, null, env));
        return "已记录环境氛围更新指令：" + env;
    }

    private double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
