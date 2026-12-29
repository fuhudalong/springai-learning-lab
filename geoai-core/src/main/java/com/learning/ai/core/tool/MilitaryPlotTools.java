package com.learning.ai.core.tool;

import com.learning.ai.core.model.MapAction;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 军事态势与军标标绘工具集（纯 Java 几何计算，零外部依赖，通过标准 GeoJSON 复用 SceneState 重放与撤回）。
 *
 * <p>提供 3 类高表现力军标原语：
 * 1. {@link #drawAttackArrow}：燕尾进攻箭头 / 曲线穿插突击方向（GeoJSON Polygon）；
 * 2. {@link #drawTacticalZone}：防线虚线 / 兵力集结区 / 合围圈（GeoJSON LineString / Polygon）；
 * 3. {@link #addMilitaryUnit}：红/蓝方标准化军标图标（指挥所、步兵、装甲、炮兵、海军、空军、渡口、目标）。</p>
 */
public class MilitaryPlotTools {

    private final SceneActionRecorder recorder;

    public MilitaryPlotTools(SceneActionRecorder recorder) {
        this.recorder = recorder;
    }

    @Tool(description = "绘制军标【进攻箭头 / 突击方向】（带经典燕尾箭身与宽箭头尖，支持直线或平滑曲线穿插）。"
            + "适合表示战役进攻路线、强渡方向、穿插迂回。")
    public String drawAttackArrow(
            @ToolParam(description = "进攻路径控制点数组，至少 2 个 [lng, lat]（第 1 点为出发阵地，最后 1 点为箭头指向目标；3 个及以上点自动生成平滑曲线箭头）")
            List<List<Double>> waypoints,
            @ToolParam(description = "箭头标注，如：中集团主攻方向") String label,
            @ToolParam(description = "阵营：red（红方/我方，默认）、blue（蓝方/敌方）、neutral（中立/橙色）") String faction
    ) {
        if (waypoints == null || waypoints.size() < 2) {
            return "进攻箭头参数无效：至少需要 2 个 [lng, lat] 路径点（起点与目标点）。";
        }
        List<double[]> pts = new ArrayList<>();
        for (List<Double> pt : waypoints) {
            if (pt == null || pt.size() < 2) {
                return "进攻箭头路径点格式无效：每个点必须为 [lng, lat]。";
            }
            double lng = pt.get(0);
            double lat = pt.get(1);
            String err = recorder.validateCoord(lng, lat);
            if (err != null) {
                return "进攻箭头坐标无效：" + err;
            }
            pts.add(new double[]{lng, lat});
        }

        List<List<Double>> polygonRing = buildAttackArrowPolygon(pts);
        if (polygonRing.size() < 4) {
            return "进攻箭头起终点距离过近，无法构造箭头多边形。";
        }

        String safeFaction = normalizeFaction(faction);
        String color = factionColor(safeFaction);
        String safeLabel = (label == null || label.isBlank()) ? "进攻方向" : label.trim();
        String entityId = recorder.nextId("mil");

        double[] mid = pts.get(pts.size() / 2);
        Map<String, Object> geometry = new LinkedHashMap<>();
        geometry.put("type", "Polygon");
        geometry.put("coordinates", List.of(polygonRing));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("entityId", entityId);
        properties.put("tacticalType", "ATTACK_ARROW");
        properties.put("faction", safeFaction);
        properties.put("name", safeLabel);
        properties.put("color", color);
        properties.put("labelPos", List.of(mid[0], mid[1]));

        Map<String, Object> feature = new LinkedHashMap<>();
        feature.put("type", "Feature");
        feature.put("geometry", geometry);
        feature.put("properties", properties);

        recorder.record(new MapAction("ADD_GEOJSON", entityId, null, null, null, safeLabel, color, feature, null));
        return "已绘制军标进攻箭头「" + safeLabel + "」(entityId=" + entityId + ", 阵营=" + safeFaction + ", 路径点=" + pts.size() + ")。";
    }

    @Tool(description = "绘制军标【防线 / 兵力集结区 / 合围圈】。"
            + "zoneType=defense_line 画虚线防线（2+点）；assembly_area 画兵力集结区/阵地（3+点）；encirclement 画合围封锁区（3+点）。")
    public String drawTacticalZone(
            @ToolParam(description = "顶点经纬度数组 [[lng, lat], ...]；防线至少 2 个点，集结区/合围圈至少 3 个点")
            List<List<Double>> coordinates,
            @ToolParam(description = "防线或区域名称，如：长江北岸防线、第7兵团集结区") String label,
            @ToolParam(description = "阵营：red（红方）、blue（蓝方）、neutral（中立）") String faction,
            @ToolParam(description = "类型：defense_line（虚线防线）| assembly_area（集结区/阵地）| encirclement（合围圈）") String zoneType
    ) {
        String safeType = zoneType == null ? "assembly_area" : zoneType.trim().toLowerCase();
        boolean isLine = "defense_line".equals(safeType);
        int minPts = isLine ? 2 : 3;
        if (coordinates == null || coordinates.size() < minPts) {
            return "参数无效：" + safeType + " 至少需要 " + minPts + " 个 [lng, lat] 顶点。";
        }

        List<List<Double>> coords = new ArrayList<>();
        double sumLng = 0;
        double sumLat = 0;
        for (List<Double> pt : coordinates) {
            if (pt == null || pt.size() < 2) {
                return "顶点格式无效：必须为 [lng, lat]。";
            }
            double lng = pt.get(0);
            double lat = pt.get(1);
            String err = recorder.validateCoord(lng, lat);
            if (err != null) {
                return "坐标无效：" + err;
            }
            coords.add(List.of(lng, lat));
            sumLng += lng;
            sumLat += lat;
        }

        double centerLng = sumLng / coords.size();
        double centerLat = sumLat / coords.size();

        if (!isLine) {
            List<Double> first = coords.get(0);
            List<Double> last = coords.get(coords.size() - 1);
            if (!first.get(0).equals(last.get(0)) || !first.get(1).equals(last.get(1))) {
                coords.add(List.of(first.get(0), first.get(1)));
            }
        }

        String safeFaction = normalizeFaction(faction);
        String color = factionColor(safeFaction);
        String safeLabel = (label == null || label.isBlank()) ? (isLine ? "防线" : "作战区") : label.trim();
        String entityId = recorder.nextId("mil");

        Map<String, Object> geometry = new LinkedHashMap<>();
        if (isLine) {
            geometry.put("type", "LineString");
            geometry.put("coordinates", coords);
        } else {
            geometry.put("type", "Polygon");
            geometry.put("coordinates", List.of(coords));
        }

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("entityId", entityId);
        properties.put("tacticalType", isLine ? "DEFENSE_LINE" : ("encirclement".equals(safeType) ? "ENCIRCLEMENT" : "ASSEMBLY_AREA"));
        properties.put("dashed", isLine || "encirclement".equals(safeType));
        properties.put("faction", safeFaction);
        properties.put("name", safeLabel);
        properties.put("color", color);
        properties.put("labelPos", List.of(centerLng, centerLat));

        Map<String, Object> feature = new LinkedHashMap<>();
        feature.put("type", "Feature");
        feature.put("geometry", geometry);
        feature.put("properties", properties);

        recorder.record(new MapAction("ADD_GEOJSON", entityId, null, null, null, safeLabel, color, feature, null));
        return "已绘制军标" + (isLine ? "防线" : "区域") + "「" + safeLabel + "」(entityId=" + entityId + ", 类型=" + safeType + ", 阵营=" + safeFaction + ")。";
    }

    @Tool(description = "在指定经纬度放置标准化【军标部队 / 指挥所 / 渡口 / 目标】图标（带红/蓝方战术框与番号标签）。")
    public String addMilitaryUnit(
            @ToolParam(description = "经度，范围 -180 到 180") double lng,
            @ToolParam(description = "纬度，范围 -90 到 90") double lat,
            @ToolParam(description = "部队番号或设施名称，如：第7兵团、前敌指挥所、裕溪口渡口") String label,
            @ToolParam(description = "阵营：red（红方/我方）、blue（蓝方/敌方）、neutral（中立）") String faction,
            @ToolParam(description = "军标类型：hq（指挥所）| infantry（步兵/集团军）| armor（装甲）| artillery（炮兵）| navy（海军/船队）| airforce（空军）| crossing（渡口/突破口）| target（目标/高地）")
            String unitType
    ) {
        String err = recorder.validateCoord(lng, lat);
        if (err != null) {
            return err;
        }
        String safeFaction = normalizeFaction(faction);
        String color = factionColor(safeFaction);
        String safeUnit = normalizeUnitType(unitType);
        String safeLabel = (label == null || label.isBlank()) ? "部队" : label.trim();
        String entityId = recorder.nextId("mil");

        Map<String, Object> geometry = new LinkedHashMap<>();
        geometry.put("type", "Point");
        geometry.put("coordinates", List.of(lng, lat));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("entityId", entityId);
        properties.put("tacticalType", "MILITARY_UNIT");
        properties.put("unitType", safeUnit);
        properties.put("faction", safeFaction);
        properties.put("name", safeLabel);
        properties.put("color", color);

        Map<String, Object> feature = new LinkedHashMap<>();
        feature.put("type", "Feature");
        feature.put("geometry", geometry);
        feature.put("properties", properties);

        recorder.record(new MapAction("ADD_GEOJSON", entityId, lng, lat, null, safeLabel, color, feature, null));
        return "已部署军标「" + safeLabel + "」(entityId=" + entityId + ", 兵种=" + safeUnit + ", 阵营=" + safeFaction + ", " + lng + ", " + lat + ")。";
    }

    // ==================== 纯数学几何：生成平滑燕尾进攻箭头多边形 ====================

    private static List<List<Double>> buildAttackArrowPolygon(List<double[]> controlPoints) {
        // 1. 若有 >=3 个控制点，用均匀二次/分段插值平滑中轴线
        List<double[]> spine = sampleSmoothSpine(controlPoints);
        int n = spine.size();
        if (n < 2) {
            return List.of();
        }

        // 用中点纬度做经度余弦补偿，防止中纬度箭头被压扁
        double midLatRad = Math.toRadians(spine.get(n / 2)[1]);
        double cosLat = Math.max(0.2, Math.cos(midLatRad));

        // 转到局部近似等距平面坐标 (x = lng * cosLat, y = lat)
        double[][] xy = new double[n][2];
        double[] cumLen = new double[n];
        for (int i = 0; i < n; i++) {
            xy[i][0] = spine.get(i)[0] * cosLat;
            xy[i][1] = spine.get(i)[1];
            if (i > 0) {
                cumLen[i] = cumLen[i - 1] + Math.hypot(xy[i][0] - xy[i - 1][0], xy[i][1] - xy[i - 1][1]);
            }
        }
        double totalLen = cumLen[n - 1];
        if (totalLen < 1e-6) {
            return List.of();
        }

        double tailHalfW = totalLen * 0.068;
        double neckHalfW = totalLen * 0.032;
        double headHalfW = totalLen * 0.095;
        double headLen = totalLen * 0.18;
        double swallowIndent = totalLen * 0.055;
        double neckDist = totalLen - headLen;

        // 找颈部点位置与切线方向
        double[] neckCenter = pointAtDistance(xy, cumLen, neckDist);
        double[] tip = xy[n - 1];
        double headDx = tip[0] - neckCenter[0];
        double headDy = tip[1] - neckCenter[1];
        double headNorm = Math.hypot(headDx, headDy);
        if (headNorm < 1e-9) {
            return List.of();
        }
        double hx = headDx / headNorm;
        double hy = headDy / headNorm;
        double hnx = -hy;
        double hny = hx;

        List<double[]> leftSide = new ArrayList<>();
        List<double[]> rightSide = new ArrayList<>();

        // 沿中轴线从尾部走到颈部，线性渐缩箭身宽度
        for (int i = 0; i < n; i++) {
            if (cumLen[i] >= neckDist) {
                break;
            }
            double t = cumLen[i] / Math.max(neckDist, 1e-9);
            double halfW = tailHalfW * (1.0 - t) + neckHalfW * t;
            double[] dir = tangentAt(xy, i);
            double nx = -dir[1];
            double ny = dir[0];
            leftSide.add(new double[]{xy[i][0] + nx * halfW, xy[i][1] + ny * halfW});
            rightSide.add(new double[]{xy[i][0] - nx * halfW, xy[i][1] - ny * halfW});
        }

        // 颈部左右点 + 箭头左右翼
        double[] neckLeft = {neckCenter[0] + hnx * neckHalfW, neckCenter[1] + hny * neckHalfW};
        double[] neckRight = {neckCenter[0] - hnx * neckHalfW, neckCenter[1] - hny * neckHalfW};
        double[] wingLeft = {neckCenter[0] + hnx * headHalfW, neckCenter[1] + hny * headHalfW};
        double[] wingRight = {neckCenter[0] - hnx * headHalfW, neckCenter[1] - hny * headHalfW};

        // 尾部内凹燕尾点
        double[] tailDir = tangentAt(xy, 0);
        double[] swallowTip = {xy[0][0] + tailDir[0] * swallowIndent, xy[0][1] + tailDir[1] * swallowIndent};

        // 顺时针闭合多边形：左尾 -> 左身 -> 左颈 -> 左翼 -> 箭尖 -> 右翼 -> 右颈 -> 右身(逆序) -> 燕尾内凹 -> 回到左尾
        List<double[]> ringXy = new ArrayList<>();
        ringXy.addAll(leftSide);
        ringXy.add(neckLeft);
        ringXy.add(wingLeft);
        ringXy.add(tip);
        ringXy.add(wingRight);
        ringXy.add(neckRight);
        for (int i = rightSide.size() - 1; i >= 0; i--) {
            ringXy.add(rightSide.get(i));
        }
        ringXy.add(swallowTip);
        ringXy.add(ringXy.get(0));

        List<List<Double>> ringLngLat = new ArrayList<>(ringXy.size());
        for (double[] p : ringXy) {
            ringLngLat.add(List.of(p[0] / cosLat, p[1]));
        }
        return ringLngLat;
    }

    private static List<double[]> sampleSmoothSpine(List<double[]> pts) {
        if (pts.size() == 2) {
            List<double[]> out = new ArrayList<>();
            int steps = 8;
            for (int i = 0; i <= steps; i++) {
                double t = (double) i / steps;
                out.add(new double[]{
                        pts.get(0)[0] + (pts.get(1)[0] - pts.get(0)[0]) * t,
                        pts.get(0)[1] + (pts.get(1)[1] - pts.get(0)[1]) * t
                });
            }
            return out;
        }
        // 使用 De Casteljau 贝塞尔采样，让 3~8 个控制点形成丝滑的穿插弧线
        List<double[]> out = new ArrayList<>();
        int samples = 20;
        for (int s = 0; s <= samples; s++) {
            double t = (double) s / samples;
            out.add(deCasteljau(pts, t));
        }
        return out;
    }

    private static double[] deCasteljau(List<double[]> pts, double t) {
        int m = pts.size();
        double[][] tmp = new double[m][2];
        for (int i = 0; i < m; i++) {
            tmp[i][0] = pts.get(i)[0];
            tmp[i][1] = pts.get(i)[1];
        }
        for (int r = 1; r < m; r++) {
            for (int i = 0; i < m - r; i++) {
                tmp[i][0] = (1 - t) * tmp[i][0] + t * tmp[i + 1][0];
                tmp[i][1] = (1 - t) * tmp[i][1] + t * tmp[i + 1][1];
            }
        }
        return tmp[0];
    }

    private static double[] pointAtDistance(double[][] xy, double[] cumLen, double dist) {
        for (int i = 1; i < xy.length; i++) {
            if (cumLen[i] >= dist) {
                double seg = Math.max(cumLen[i] - cumLen[i - 1], 1e-9);
                double f = (dist - cumLen[i - 1]) / seg;
                return new double[]{
                        xy[i - 1][0] + (xy[i][0] - xy[i - 1][0]) * f,
                        xy[i - 1][1] + (xy[i][1] - xy[i - 1][1]) * f
                };
            }
        }
        return xy[xy.length - 1];
    }

    private static double[] tangentAt(double[][] xy, int i) {
        int prev = Math.max(0, i - 1);
        int next = Math.min(xy.length - 1, i + 1);
        double dx = xy[next][0] - xy[prev][0];
        double dy = xy[next][1] - xy[prev][1];
        double len = Math.hypot(dx, dy);
        if (len < 1e-9) {
            return new double[]{1, 0};
        }
        return new double[]{dx / len, dy / len};
    }

    private static String normalizeFaction(String faction) {
        if (faction == null || faction.isBlank()) return "red";
        String f = faction.trim().toLowerCase();
        if ("blue".equals(f) || "蓝".equals(f) || "蓝方".equals(f)) return "blue";
        if ("neutral".equals(f) || "yellow".equals(f) || "orange".equals(f)) return "neutral";
        return "red";
    }

    private static String factionColor(String faction) {
        return switch (faction) {
            case "blue" -> "#3b82f6";
            case "neutral" -> "#f59e0b";
            default -> "#ef4444";
        };
    }

    private static String normalizeUnitType(String unitType) {
        if (unitType == null || unitType.isBlank()) return "infantry";
        return switch (unitType.trim().toLowerCase()) {
            case "hq", "armor", "artillery", "navy", "airforce", "crossing", "target" -> unitType.trim().toLowerCase();
            default -> "infantry";
        };
    }
}
