package com.learning.ai.core.tool;

import com.learning.ai.core.scene.SceneNode;
import com.learning.ai.core.scene.ScenePatch;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 地球镜头与外观氛围控制工具集（5 合 2 正交入口：setCamera + configureGlobe）。
 *
 * <p>底层写入 4 个系统槽位节点：$camera / $basemap / $basemap_filter / $environment。
 * 一次 configureGlobe 可同时切换底图、滤镜与光照，减少多轮 LLM 往返。</p>
 */
public class GlobeControlTools {

    private static final Set<String> SUPPORTED_BASEMAPS = Set.of(
            "default", "amap_satellite", "amap_road", "osm",
            "carto_dark", "arcgis_satellite", "tianditu", "custom"
    );

    private static final Set<String> SUPPORTED_THEMES = Set.of(
            "default", "dark", "night", "blueprint", "vintage"
    );

    private static final Set<String> SUPPORTED_TIMES = Set.of(
            "dawn", "noon", "dusk", "midnight"
    );

    private final SceneActionRecorder recorder;

    public GlobeControlTools(SceneActionRecorder recorder) {
        this.recorder = recorder;
    }

    @Tool(description = "控制三维地球相机视角：mode=fly 飞到指定经纬度与高度；mode=reset 复位到默认中国全图视角（不自动打点，需打点请单独调用标绘工具）。")
    public String setCamera(
            @ToolParam(description = "相机模式：fly（飞往目标）| reset（复位中国全图）") String mode,
            @ToolParam(description = "目标经度 -180~180（mode=fly 必填）", required = false) Double lng,
            @ToolParam(description = "目标纬度 -90~90（mode=fly 必填）", required = false) Double lat,
            @ToolParam(description = "相机高度米：看景点 2500，看城市 50000，看跨城连线 1500000（默认 50000）", required = false) Double height
    ) {
        String safeMode = (mode == null || mode.isBlank()) ? "fly" : mode.trim().toLowerCase();
        if ("reset".equals(safeMode)) {
            recorder.record(ScenePatch.remove("$camera"));
            return "已复位三维地球相机至默认中国全图视角。";
        }
        if (!"fly".equals(safeMode)) {
            return "不支持的相机模式 mode=" + mode + "，可选值：fly | reset。";
        }
        if (lng == null || lat == null) {
            return "mode=fly 时必须提供经度 lng 与纬度 lat。";
        }
        String err = recorder.validateCoord(lng, lat);
        if (err != null) return err;

        double safeHeight = (height != null && height > 0 && height <= 20_000_000) ? height : 50_000;
        Map<String, Object> camSpec = new LinkedHashMap<>();
        camSpec.put("lng", lng);
        camSpec.put("lat", lat);
        camSpec.put("height", safeHeight);
        recorder.record(ScenePatch.upsertSystem(
                "$camera", "sys.camera", "当前视角",
                String.format("(%.4f, %.4f) 高度 %.0fm", lng, lat, safeHeight), camSpec
        ));
        return String.format("已移动镜头至 (%.4f, %.4f)，高度 %.0f 米。", lng, lat, safeHeight);
    }

    @Tool(description = "一次性配置三维地球外观（底图瓦片源、配色滤镜、昼夜光照与雾效；仅传需要修改的参数，不传的参数保持当前状态）。")
    public String configureGlobe(
            @ToolParam(description = "底图源：default | amap_satellite | amap_road | osm | carto_dark | arcgis_satellite | tianditu | custom", required = false) String basemap,
            @ToolParam(description = "仅 basemap=custom 时必填，含 {z}/{x}/{y} 的 http(s) 模板地址", required = false) String customTileUrl,
            @ToolParam(description = "底图滤镜主题：default | dark | night | blueprint | vintage", required = false) String theme,
            @ToolParam(description = "亮度倍率 0.2~2.5", required = false) Double brightness,
            @ToolParam(description = "对比度倍率 0.5~2.5", required = false) Double contrast,
            @ToolParam(description = "饱和度倍率 0.0~2.5", required = false) Double saturation,
            @ToolParam(description = "环境时段：dawn(黎明) | noon(正午) | dusk(黄昏) | midnight(午夜)", required = false) String timeOfDay,
            @ToolParam(description = "是否开启地球太阳光照阴影", required = false) Boolean enableLighting,
            @ToolParam(description = "是否开启大气雾效", required = false) Boolean enableFog
    ) {
        List<String> changes = new ArrayList<>();

        // 1. 底图瓦片源 ($basemap)
        if (basemap != null && !basemap.isBlank()) {
            String safeProvider = basemap.trim().toLowerCase();
            if (!SUPPORTED_BASEMAPS.contains(safeProvider)) {
                return "不支持的底图源 basemap=" + safeProvider + "，可选值：" + SUPPORTED_BASEMAPS;
            }
            Map<String, Object> spec = new LinkedHashMap<>();
            spec.put("provider", safeProvider);
            if ("custom".equals(safeProvider)) {
                if (customTileUrl == null || customTileUrl.isBlank()) {
                    return "basemap=custom 时必须提供 customTileUrl。";
                }
                String url = customTileUrl.trim();
                if (!(url.startsWith("http://") || url.startsWith("https://"))
                        || !url.contains("{z}") || !url.contains("{x}") || !url.contains("{y}")) {
                    return "自定义底图 URL 必须是包含 {z}/{x}/{y} 的 http(s) 模板地址：" + url;
                }
                spec.put("customUrl", url);
            }
            recorder.record(ScenePatch.upsertSystem("$basemap", "sys.basemap", safeProvider, safeProvider, spec));
            changes.add("底图=" + safeProvider);
        }

        // 2. 底图滤镜 ($basemap_filter)
        boolean hasFilterChange = (theme != null && !theme.isBlank())
                || brightness != null || contrast != null || saturation != null;
        if (hasFilterChange) {
            String safeTheme = (theme != null && !theme.isBlank()) ? theme.trim().toLowerCase() : null;
            if (safeTheme != null && !SUPPORTED_THEMES.contains(safeTheme)) {
                return "不支持的滤镜主题 theme=" + safeTheme + "，可选值：" + SUPPORTED_THEMES;
            }
            Map<String, Object> spec = new LinkedHashMap<>();
            if (safeTheme != null) spec.put("theme", safeTheme);
            if (brightness != null && brightness > 0) spec.put("brightness", clamp(brightness, 0.2, 2.5));
            if (contrast != null && contrast > 0) spec.put("contrast", clamp(contrast, 0.5, 2.5));
            if (saturation != null && saturation >= 0) spec.put("saturation", clamp(saturation, 0.0, 2.5));

            if (safeTheme != null || !recorder.sceneState().hasNode("$basemap_filter")) {
                String effectiveTheme = safeTheme != null ? safeTheme : "default";
                spec.putIfAbsent("theme", effectiveTheme);
                recorder.record(ScenePatch.upsertSystem("$basemap_filter", "sys.basemap_filter", effectiveTheme, effectiveTheme, spec));
            } else {
                recorder.record(ScenePatch.patch("$basemap_filter", null, null, spec));
            }
            changes.add("滤镜=" + spec);
        }

        // 3. 环境光照与雾效 ($environment)
        boolean hasEnvChange = (timeOfDay != null && !timeOfDay.isBlank())
                || enableLighting != null || enableFog != null;
        if (hasEnvChange) {
            String safeTime = (timeOfDay != null && !timeOfDay.isBlank()) ? timeOfDay.trim().toLowerCase() : null;
            if (safeTime != null && !SUPPORTED_TIMES.contains(safeTime)) {
                return "不支持的环境时段 timeOfDay=" + safeTime + "，可选值：" + SUPPORTED_TIMES;
            }
            SceneNode existingEnv = recorder.sceneState().getNode("$environment");
            Map<String, Object> spec = new LinkedHashMap<>();
            if (existingEnv == null) {
                spec.put("timeOfDay", safeTime != null ? safeTime : "noon");
                spec.put("enableLighting", enableLighting != null ? enableLighting : false);
                spec.put("enableFog", enableFog != null ? enableFog : true);
                spec.put("skyAtmosphere", true);
                String label = String.valueOf(spec.get("timeOfDay"));
                recorder.record(ScenePatch.upsertSystem("$environment", "sys.environment", label, label, spec));
            } else {
                if (safeTime != null) spec.put("timeOfDay", safeTime);
                if (enableLighting != null) spec.put("enableLighting", enableLighting);
                if (enableFog != null) spec.put("enableFog", enableFog);
                recorder.record(ScenePatch.patch("$environment", safeTime, safeTime, spec));
            }
            changes.add("环境=" + spec);
        }

        if (changes.isEmpty()) {
            return "未提供任何地球外观变更参数（basemap / theme / timeOfDay / enableLighting / enableFog）。";
        }
        return "已更新三维地球外观：" + String.join("，", changes) + "。";
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
