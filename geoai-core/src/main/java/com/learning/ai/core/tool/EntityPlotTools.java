package com.learning.ai.core.tool;

import com.learning.ai.core.scene.SceneNode;
import com.learning.ai.core.scene.ScenePatch;
import com.learning.ai.core.scene.SceneState;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 常规地图要素标绘、生命周期管理与测距工具集（5 个正交工具：点/线/面 + manageEntity + 测距）。
 */
public class EntityPlotTools {

    private static final double EARTH_RADIUS_KM = 6371.0088;

    private final SceneActionRecorder recorder;

    public EntityPlotTools(SceneActionRecorder recorder) {
        this.recorder = recorder;
    }

    @Tool(description = "在地图指定经纬度（WGS84）添加一个点标注（不移动相机）")
    public String addMarker(
            @ToolParam(description = "经度，范围 -180 到 180") double lng,
            @ToolParam(description = "纬度，范围 -90 到 90") double lat,
            @ToolParam(description = "标注点名称") String label,
            @ToolParam(description = "颜色英文名或十六进制，如 red、cyan、yellow、orange、lime") String color,
            @ToolParam(description = "可选：归属图层 ID，不传归入默认层 layer-default", required = false) String layerId
    ) {
        String err = recorder.validateCoord(lng, lat);
        if (err != null) {
            return err;
        }
        String safeLabel = (label == null || label.isBlank()) ? "标注点" : label.trim();
        String safeColor = (color == null || color.isBlank()) ? "yellow" : color.trim();
        String targetLayer = recorder.resolveLayerId(layerId, SceneState.DEFAULT_LAYER_ID);
        String id = recorder.nextId("m");

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("lng", lng);
        spec.put("lat", lat);
        spec.put("color", safeColor);

        String summary = String.format("颜色=%s | coord=(%.4f, %.4f)", safeColor, lng, lat);
        recorder.record(ScenePatch.upsert(id, "geo.marker", targetLayer, safeLabel, summary, spec));
        return "已标注「" + safeLabel + "」(id=" + id + ", layer=" + targetLayer + ", " + lng + ", " + lat + ")。";
    }

    @Tool(description = "在两点之间绘制一条折线连线")
    public String drawLine(
            @ToolParam(description = "起点经度，范围 -180 到 180") double startLng,
            @ToolParam(description = "起点纬度，范围 -90 到 90") double startLat,
            @ToolParam(description = "终点经度，范围 -180 到 180") double endLng,
            @ToolParam(description = "终点纬度，范围 -90 到 90") double endLat,
            @ToolParam(description = "连线名称或说明") String label,
            @ToolParam(description = "线条颜色，如 cyan、red、yellow、orange、lime") String color,
            @ToolParam(description = "可选：归属图层 ID，不传归入默认层 layer-default", required = false) String layerId
    ) {
        String err1 = recorder.validateCoord(startLng, startLat);
        if (err1 != null) return "起点参数无效：" + err1;
        String err2 = recorder.validateCoord(endLng, endLat);
        if (err2 != null) return "终点参数无效：" + err2;

        String safeLabel = (label == null || label.isBlank()) ? "连线" : label.trim();
        String safeColor = (color == null || color.isBlank()) ? "cyan" : color.trim();
        String targetLayer = recorder.resolveLayerId(layerId, SceneState.DEFAULT_LAYER_ID);
        String id = recorder.nextId("g");

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("coordinates", List.of(List.of(startLng, startLat), List.of(endLng, endLat)));
        spec.put("color", safeColor);
        spec.put("width", 4);
        spec.put("dashed", false);

        String summary = String.format("颜色=%s | (%.3f, %.3f)→(%.3f, %.3f)", safeColor, startLng, startLat, endLng, endLat);
        recorder.record(ScenePatch.upsert(id, "geo.line", targetLayer, safeLabel, summary, spec));
        return "已绘制连线「" + safeLabel + "」(id=" + id + ", layer=" + targetLayer + ")。";
    }

    @Tool(description = "在地图上绘制一个多边形区域，适合圈定城市/湖泊/警戒区")
    public String drawPolygon(
            @ToolParam(description = "顶点经纬度数组，至少 3 个点，每个元素为 [lng, lat]") List<List<Double>> coordinates,
            @ToolParam(description = "区域名称") String label,
            @ToolParam(description = "区域颜色，如 cyan、red、yellow、orange、lime") String color,
            @ToolParam(description = "可选：归属图层 ID，不传归入默认层 layer-default", required = false) String layerId
    ) {
        if (coordinates == null || coordinates.size() < 3) {
            return "多边形参数无效：至少需要 3 个 [lng, lat] 顶点。";
        }
        List<List<Double>> ring = new ArrayList<>();
        double sumLng = 0, sumLat = 0;
        for (List<Double> pt : coordinates) {
            if (pt == null || pt.size() < 2) {
                return "多边形参数无效：每个顶点必须包含 [lng, lat]。";
            }
            double lng = pt.get(0);
            double lat = pt.get(1);
            String err = recorder.validateCoord(lng, lat);
            if (err != null) return "多边形顶点无效：" + err;
            ring.add(List.of(lng, lat));
            sumLng += lng;
            sumLat += lat;
        }

        String safeLabel = (label == null || label.isBlank()) ? "区域" : label.trim();
        String safeColor = (color == null || color.isBlank()) ? "cyan" : color.trim();
        String targetLayer = recorder.resolveLayerId(layerId, SceneState.DEFAULT_LAYER_ID);
        String id = recorder.nextId("g");

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("coordinates", ring);
        spec.put("color", safeColor);
        spec.put("fillAlpha", 0.32);
        spec.put("labelPos", List.of(sumLng / ring.size(), sumLat / ring.size()));

        String summary = String.format("颜色=%s | %d顶点 中心(%.3f, %.3f)", safeColor, ring.size(), sumLng / ring.size(), sumLat / ring.size());
        recorder.record(ScenePatch.upsert(id, "geo.polygon", targetLayer, safeLabel, summary, spec));
        return "已绘制多边形「" + safeLabel + "」(id=" + id + ", layer=" + targetLayer + ", 顶点数=" + ring.size() + ")。";
    }

    @Tool(description = "修改单个已有标绘要素、删除单个要素，或清空全图所有标绘。"
            + "op 必填：update（按 entityId 改色/改名/换图层）| remove（按 entityId 删除单个要素）| clear_all（清空全部标绘图层与要素，保留底图与光照）。")
    public String manageEntity(
            @ToolParam(description = "操作类型：update | remove | clear_all") String op,
            @ToolParam(description = "目标要素 id（op=update 或 remove 时必填，见当前场景摘要）", required = false) String entityId,
            @ToolParam(description = "新颜色英文名或十六进制（op=update 时可选）", required = false) String newColor,
            @ToolParam(description = "新名称标签（op=update 时可选）", required = false) String newLabel,
            @ToolParam(description = "迁移到的目标图层 ID（op=update 时可选）", required = false) String targetLayerId
    ) {
        String safeOp = op == null ? "" : op.trim().toLowerCase();
        if ("clear_all".equals(safeOp)) {
            recorder.record(ScenePatch.clearAll());
            return "已清空全部标绘图层与要素（保留底图与环境设置）。";
        }

        if (entityId == null || entityId.isBlank() || entityId.trim().startsWith("$")) {
            return "要素 entityId 无效，请核对场景摘要中的要素 ID。";
        }
        String id = entityId.trim();
        SceneNode target = recorder.sceneState().getNode(id);
        if (target == null) {
            return "未找到要素 id=" + id + "，请核对当前场景摘要中的 ID。";
        }
        if (target.isLayer()) {
            return "id=" + id + " 是图层容器，请改用 manageLayer 工具管理图层。";
        }

        if ("remove".equals(safeOp)) {
            recorder.record(ScenePatch.remove(id));
            return "已删除要素 " + id + "。";
        }

        if ("update".equals(safeOp)) {
            String safeColor = (newColor == null || newColor.isBlank()) ? null : newColor.trim();
            String safeLabel = (newLabel == null || newLabel.isBlank()) ? null : newLabel.trim();
            String safeLayer = (targetLayerId == null || targetLayerId.isBlank() || targetLayerId.trim().startsWith("$"))
                    ? null
                    : targetLayerId.trim();
            if (safeColor == null && safeLabel == null && safeLayer == null) {
                return "未指定要修改的新颜色、新名称或目标图层。";
            }
            Map<String, Object> specPatch = safeColor != null ? Map.of("color", safeColor) : null;
            String nextSummary = (safeColor != null && target.summary() != null && target.summary().contains("颜色="))
                    ? target.summary().replaceFirst("颜色=[^|\\s]+", "颜色=" + safeColor)
                    : null;
            recorder.record(new ScenePatch(ScenePatch.Op.PATCH, id, null, safeLayer, safeLabel, nextSummary, specPatch));
            return "已更新要素 " + id + "（color=" + safeColor + ", name=" + safeLabel + ", layer=" + safeLayer + "）。";
        }

        return "不支持的要素操作 op=" + op + "，可选值：update | remove | clear_all。";
    }

    @Tool(description = "使用 Haversine 球面公式精确计算两个经纬度点之间的直线距离（公里）。")
    public String calculateDistanceKm(
            @ToolParam(description = "点1经度") double lng1,
            @ToolParam(description = "点1纬度") double lat1,
            @ToolParam(description = "点2经度") double lng2,
            @ToolParam(description = "点2纬度") double lat2
    ) {
        String err1 = recorder.validateCoord(lng1, lat1);
        if (err1 != null) return "点1参数无效：" + err1;
        String err2 = recorder.validateCoord(lng2, lat2);
        if (err2 != null) return "点2参数无效：" + err2;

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
