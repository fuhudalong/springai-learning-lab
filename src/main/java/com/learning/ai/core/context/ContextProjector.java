package com.learning.ai.core.context;

import com.learning.ai.core.protocol.HistoryEntry;
import com.learning.ai.core.protocol.HistoryEventType;
import com.learning.ai.core.scene.SceneState;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 上下文投影器（对标 ba/host/projections + prompting 的核心思想，纯 Java 无框架依赖）。
 *
 * 解决两大核心问题：
 * 1. 【消灭双份真相】不再使用单独的 spring_ai_chat_memory 窗口表；
 *    每次推理直接从 agent_history（唯一真相源）投影出最近 K 轮对话，撤回后上下文 100% 一致；
 * 2. 【解耦地图规模与 Token 消耗】把 SceneState 压缩成几行轻量摘要注入 SystemMessage，
 *    让模型始终知道当前地球上有哪些实体（含 entityId）、底图和环境，避免盲猜或多余调用；
 * 3. 【工具输出截断】防止未来 PostGIS / RAG 返回超大文本撑爆模型上下文窗口。
 */
public class ContextProjector {

    public static final int DEFAULT_MAX_HISTORY_MESSAGES = 12; // 约最近 6 轮（一问一答 = 2 条）
    public static final int DEFAULT_MAX_TOOL_OUTPUT_CHARS = 4000;

    private final int maxHistoryMessages;
    private final int maxToolOutputChars;

    public ContextProjector() {
        this(DEFAULT_MAX_HISTORY_MESSAGES, DEFAULT_MAX_TOOL_OUTPUT_CHARS);
    }

    public ContextProjector(int maxHistoryMessages, int maxToolOutputChars) {
        this.maxHistoryMessages = Math.max(2, maxHistoryMessages);
        this.maxToolOutputChars = Math.max(200, maxToolOutputChars);
    }

    /**
     * 将系统提示词 + 当前地球场景摘要 + 最近 K 轮历史对话 + 本轮用户输入，投影为喂给大模型的 Message 列表。
     */
    public List<Message> project(
            String baseSystemPrompt,
            List<HistoryEntry> historyEntries,
            SceneState currentScene,
            String currentUserInput
    ) {
        List<Message> messages = new ArrayList<>();

        // 1. SystemMessage = 角色规范 + 当前地球场景实时摘要
        StringBuilder sysBuilder = new StringBuilder(baseSystemPrompt);
        if (currentScene != null) {
            sysBuilder.append("\n\n【当前地球实时状态摘要（自动注入，无需重复猜）】\n")
                    .append(currentScene.toSummaryText());
        }
        messages.add(new SystemMessage(sysBuilder.toString()));

        // 2. 从 agent_history 中提取对话消息（USER_MESSAGE / FINAL），仅保留最近 maxHistoryMessages 条
        List<Message> turnMessages = new ArrayList<>();
        if (historyEntries != null) {
            for (HistoryEntry entry : historyEntries) {
                if (entry == null || entry.eventType() == null || entry.content() == null || entry.content().isBlank()) {
                    continue;
                }
                if (entry.eventType() == HistoryEventType.USER_MESSAGE) {
                    turnMessages.add(new UserMessage(entry.content()));
                } else if (entry.eventType() == HistoryEventType.FINAL) {
                    turnMessages.add(new AssistantMessage(entry.content()));
                }
            }
        }
        if (turnMessages.size() > maxHistoryMessages) {
            turnMessages = turnMessages.subList(turnMessages.size() - maxHistoryMessages, turnMessages.size());
        }
        messages.addAll(turnMessages);

        // 3. 追加本轮用户输入
        messages.add(new UserMessage(currentUserInput));
        return messages;
    }

    /**
     * 工具输出截断保护：保留头部关键信息并提示已截断，防止单次工具输出撑爆模型上下文。
     */
    public String truncateToolOutput(String raw) {
        if (raw == null || raw.length() <= maxToolOutputChars) {
            return raw == null ? "" : raw;
        }
        int omitted = raw.length() - maxToolOutputChars;
        return raw.substring(0, maxToolOutputChars)
                + "\n...[已截断，共省略 " + omitted + " 字符；请缩小查询范围或按需分步查询]";
    }
}
