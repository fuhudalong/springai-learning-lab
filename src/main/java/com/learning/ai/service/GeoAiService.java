package com.learning.ai.service;

import com.learning.ai.model.GeoAgentResponse;
import com.learning.ai.model.MapAction;
import com.learning.ai.tool.GeoAgentTools;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Service;

/**
 * GeoAI 编排服务：
 * 1. parseCommand（W1 单指令模式）：一句话 → 单个 MapAction JSON
 * 2. runAgent（W2 多工具 Agent 模式）：一句话 → 模型自主多次调用 Tool → 返回总结 + MapAction 动作队列
 */
@Service
public class GeoAiService {

    private static final String GEO_SYSTEM_PROMPT = """
            你是一个三维 GIS（CesiumJS）智能地图助手。
            你的任务是根据用户的自然语言，返回严格符合 MapAction 结构的操作指令：
            1. action 只能取以下值之一：
               - "FLY_TO"：飞到某个地点（可选同时在目的地打点 label）
               - "ADD_MARKER"：在某个地点添加标注点（不强行大幅拉近）
               - "CLEAR_MARKERS"：清空所有标注点
               - "RESET_VIEW"：回到默认全球/中国视角
               - "CHAT"：用户只是在聊天或问知识，不需要操作地图
            2. lng 是经度（-180 到 180），lat 是纬度（-90 到 90），height 是相机高度（米，城市看 50000，景点看 2000）。
            3. color 建议使用英文常见颜色名，如 "red"、"yellow"、"cyan"、"orange"、"lime"。
            4. reply 用简洁中文告诉用户你准备怎么操作地图，或直接回答问题。
            5. 如果涉及 FLY_TO / ADD_MARKER 但用户没给坐标，请根据你的地理知识填写准确经纬度（WGS84）。
            """;

    private static final String GEO_AGENT_SYSTEM_PROMPT = """
            你是一个三维 GIS（CesiumJS）多工具智能助手。
            你拥有一组地图操作与空间计算工具，可以根据用户需求**自主决定不调用、调用 1 次或连续调用多个工具**：
            1. 用户要求去某地、标多个点、两点连线、清空或复位视角时，直接调用对应工具完成每一步操作。
            2. 涉及“计算两点距离”时，必须调用 calculateDistanceKm 工具拿到精确结果，不要心算猜测。
            3. 如果用户要求画跨城连线并看清全貌，可以先 addMarker 标起点和终点，再 drawLine 连线，最后 flyTo 到两地中点（合理提高相机高度，例如跨省约 1500000~2500000 米，同城约 15000~50000 米）。
            4. 所有坐标请使用 WGS84 经纬度。如果只是普通聊天或问答，可以不调用任何工具直接回复。
            5. 工具执行完毕后，用简洁清晰的中文总结你执行了哪些操作以及计算结果。
            """;

    private final ChatClient chatClient;

    public GeoAiService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /**
     * W1 单步指令模式（保留用于对比测试）：按 sessionId 隔离多轮记忆。
     */
    public MapAction parseCommand(String sessionId, String userMessage) {
        return chatClient.prompt()
                .system(GEO_SYSTEM_PROMPT)
                .user(userMessage)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sessionId))
                .call()
                .entity(MapAction.class);
    }

    /**
     * W2 多工具 Agent 模式（方向 A）：
     * 每次请求创建一个独立的 GeoAgentTools 实例收集动作，避免并发串台。
     */
    public GeoAgentResponse runAgent(String sessionId, String userMessage) {
        GeoAgentTools tools = new GeoAgentTools();
        String reply = chatClient.prompt()
                .system(GEO_AGENT_SYSTEM_PROMPT)
                .user(userMessage)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sessionId))
                .tools(tools)
                .call()
                .content();
        return new GeoAgentResponse(reply, tools.getActions());
    }
}
