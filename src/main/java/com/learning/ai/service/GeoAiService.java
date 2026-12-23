package com.learning.ai.service;

import com.learning.ai.model.MapAction;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

/**
 * GeoAI 编排服务：把用户的自然语言指令翻译成 Cesium 可执行的 MapAction JSON。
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

    private final ChatClient chatClient;

    public GeoAiService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    public MapAction parseCommand(String userMessage) {
        return chatClient.prompt()
                .system(GEO_SYSTEM_PROMPT)
                .user(userMessage)
                .call()
                .entity(MapAction.class);
    }
}
