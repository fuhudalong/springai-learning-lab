package com.learning.ai.host.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 地理编码工具（位于 host/tool/ 的首个外部 I/O 工具示范）。
 *
 * 架构意义（为什么不放进 core/tool/GeoAgentTools？）：
 * - core/tool 只放纯内存、零网络、确定性可重放的原语；
 * - 本类需要发起外部 HTTP 请求（天地图 / OpenStreetMap Nominatim），属于基础设施 I/O，
 *   因此放在 host/tool/，再由 host/config/AiClientConfig 通过 externalTools 注入给 GeoAgentEngine，
 *   完美遵守 server -> host -> core 单向依赖！
 */
@Component
public class GeocodeTools {

    private static final Logger log = LoggerFactory.getLogger(GeocodeTools.class);

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String tiandituTk;

    public GeocodeTools(
            ObjectMapper objectMapper,
            @Value("${TIANDITU_TK:}") String tiandituTk
    ) {
        this.objectMapper = objectMapper;
        this.tiandituTk = tiandituTk != null ? tiandituTk.trim() : "";
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .build();
    }

    @Tool(description = "地理编码查询：根据地名、城市、景点、建筑或地址查询真实的 WGS84 经纬度坐标（防止凭记忆猜错坐标）。在标绘具体地点前应优先调用此工具。")
    public String geocode(
            @ToolParam(description = "要查询的地名或地址，例如“北京故宫博物院”、“上海东方明珠”、“武汉大学”") String placeName
    ) {
        if (placeName == null || placeName.isBlank()) {
            return "查询地名不能为空。";
        }
        String query = placeName.trim();

        // 1. 若配置了天地图服务端 Key（TIANDITU_TK），优先走国内低延迟天地图地理编码（CGCS2000/WGS84）
        if (!tiandituTk.isEmpty()) {
            String tdtResult = tryTianditu(query);
            if (tdtResult != null) {
                return tdtResult;
            }
        }

        // 2. 默认免 Key 走 OpenStreetMap Nominatim 全球标准 WGS84 地理编码
        return queryNominatim(query);
    }

    private String tryTianditu(String query) {
        try {
            String dsJson = "{\"keyWord\":\"" + query.replace("\"", "") + "\"}";
            String url = "https://api.tianditu.gov.cn/geocoder?ds="
                    + URLEncoder.encode(dsJson, StandardCharsets.UTF_8)
                    + "&tk=" + URLEncoder.encode(tiandituTk, StandardCharsets.UTF_8);

            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .header("User-Agent", "GeoAI-Workbench/1.0")
                    .GET()
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode root = objectMapper.readTree(resp.body());
                JsonNode loc = root.path("location");
                if (!loc.isMissingNode() && loc.has("lon") && loc.has("lat")) {
                    double lng = loc.path("lon").asDouble();
                    double lat = loc.path("lat").asDouble();
                    String level = loc.path("level").asText("");
                    return String.format("天地图地理编码结果 [%s]：WGS84 坐标 lng=%.6f, lat=%.6f（级别：%s）",
                            query, lng, lat, level);
                }
            }
        } catch (Exception ex) {
            log.warn("[Geocode] 天地图查询异常，自动降级 Nominatim: {}", ex.getMessage());
        }
        return null;
    }

    private String queryNominatim(String query) {
        try {
            String url = "https://nominatim.openstreetmap.org/search?q="
                    + URLEncoder.encode(query, StandardCharsets.UTF_8)
                    + "&format=jsonv2&limit=3&accept-language=zh-CN";

            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(6))
                    .header("User-Agent", "GeoAI-Workbench-LearningLab/1.0")
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return "在线地理编码服务返回状态码 " + resp.statusCode() + "，请尝试换更标准的地名或使用已知近似坐标。";
            }

            JsonNode arr = objectMapper.readTree(resp.body());
            if (!arr.isArray() || arr.isEmpty()) {
                return "未查到与「" + query + "」匹配的坐标，请尝试补充省市前缀（如“北京市故宫”）后重试。";
            }

            StringBuilder sb = new StringBuilder();
            sb.append("「").append(query).append("」的 WGS84 真实坐标检索结果（共 ").append(arr.size()).append(" 条）：\n");
            for (int i = 0; i < arr.size(); i++) {
                JsonNode item = arr.get(i);
                String name = item.path("display_name").asText("");
                double lat = Double.parseDouble(item.path("lat").asText("0"));
                double lng = Double.parseDouble(item.path("lon").asText("0"));
                String category = item.path("type").asText("");
                sb.append(i + 1).append(". lng=").append(String.format("%.6f", lng))
                        .append(", lat=").append(String.format("%.6f", lat))
                        .append(" | 类型=").append(category)
                        .append(" | 全称=").append(name).append("\n");
            }
            return sb.toString().trim();
        } catch (Exception ex) {
            log.warn("[Geocode] Nominatim 查询超时或网络受限 query={}: {}", query, ex.getMessage());
            return "在线地理编码网络请求超时（" + ex.getClass().getSimpleName()
                    + "），当前网络可能无法直连 Nominatim；你可暂用常识坐标并在回复中说明为估算坐标。";
        }
    }
}
