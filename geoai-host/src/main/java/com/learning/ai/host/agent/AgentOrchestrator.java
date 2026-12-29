package com.learning.ai.host.agent;

import com.learning.ai.core.agent.AgentLoop;
import com.learning.ai.core.agent.AgentProfile;
import com.learning.ai.core.agent.JournalMode;
import com.learning.ai.core.context.ContextBlock;
import com.learning.ai.core.context.ContextProjector;
import com.learning.ai.core.context.ContextProvider;
import com.learning.ai.core.model.AgentEvent;
import com.learning.ai.core.model.AgentRunResult;
import com.learning.ai.core.protocol.HistoryEntry;
import com.learning.ai.core.protocol.HistoryEventType;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.ModelRole;
import com.learning.ai.core.protocol.RunStatus;
import com.learning.ai.core.tool.PlanTools;
import com.learning.ai.core.tool.Toolset;
import com.learning.ai.tool.KnowledgeTools;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 纯通用 Agent 宿主编排器（替代旧的 MainGeoAgent，零 GIS/业务领域硬编码）。
 *
 * <h3>核心职责</h3>
 * <ol>
 *   <li>加载线性会话历史并写入本轮 {@code USER_MESSAGE}；</li>
 *   <li>收集外挂 {@link ContextProvider} 产出的动态 {@link ContextBlock}（如 @知识库、未来 MCP Resources）；</li>
 *   <li>装配通用工具集（{@link PlanTools}、{@link KnowledgeTools} 与未来动态挂载的 MCP 工具），经 {@link Toolset} 门禁校验；</li>
 *   <li>组装 {@link AgentProfile} 与动静分离的上下文消息，驱动纯通用的 {@link AgentLoop}。</li>
 * </ol>
 */
@Component
public class AgentOrchestrator {

    public static final int DEFAULT_MAX_STEPS = 6;

    private static final String DEFAULT_SYSTEM_PROMPT = """
            你是通用智能体助手。
            1. 普通问答直接用简洁准确的中文回复，不要调用无关工具。
            2. 需要调用工具获取信息或执行操作时，必须直接发起真实 Tool Call；严禁在正文里输出伪造的工具调用 JSON 或虚构工具结果。
            3. 遇到 3 步以上的复杂多阶段任务时，先调用 updatePlan 列出清晰步骤，并在推进过程中及时更新状态。
            4. 当用户 @ 指定了知识库或询问私有文档内容时，优先调用 searchKnowledge 检索原文；回答时标注引用文档名与章节，查不到就如实说明，严禁编造。
            5. 所有工具执行完毕后，用结构清晰、简洁的中文总结结果。
            """;

    private final AgentLoop agentLoop;
    private final HistoryStore historyStore;
    private final ContextProjector contextProjector;
    private final KnowledgeTools knowledgeTools;
    private final List<ContextProvider> contextProviders;

    public AgentOrchestrator(
            AgentLoop agentLoop,
            HistoryStore historyStore,
            ContextProjector contextProjector,
            KnowledgeTools knowledgeTools,
            List<ContextProvider> contextProviders
    ) {
        this.agentLoop = agentLoop;
        this.historyStore = historyStore;
        this.contextProjector = contextProjector;
        this.knowledgeTools = knowledgeTools;
        this.contextProviders = contextProviders != null ? List.copyOf(contextProviders) : List.of();
    }

    public AgentRunResult run(
            String sessionId,
            String runId,
            String userInput,
            int maxSteps,
            String modelEndpointId,
            String thinkingLevel,
            List<String> kbIds,
            BooleanSupplier isCancelled,
            Consumer<AgentEvent> eventSink
    ) {
        int safeMaxSteps = Math.max(1, Math.min(maxSteps, 12));

        // 1. 读取唯一历史真相并记录本轮用户原始输入
        List<HistoryEntry> priorHistory = historyStore.loadHistory(sessionId);
        historyStore.appendEvent(sessionId, runId, RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, userInput, Map.of());

        // 2. 组装通用工具池（内置进度规划 + 知识库检索；未来无缝追加动态 MCP 工具）
        List<Object> toolBeans = new ArrayList<>();
        toolBeans.add(new PlanTools(eventSink));
        toolBeans.add(knowledgeTools);
        Toolset toolset = Toolset.from(toolBeans);
        ToolCallback[] mainCallbacks = toolset.excluding(Set.of());

        // 3. 收集全部动态上下文块（保持 SystemMessage 100% 纯静态以命中 KV Cache）
        List<ContextBlock> dynamicBlocks = collectDynamicContexts(sessionId, runId, userInput, kbIds);
        AgentProfile profile = new AgentProfile(
                "main", ModelRole.SMART, DEFAULT_SYSTEM_PROMPT, safeMaxSteps, modelEndpointId, thinkingLevel
        );
        List<Message> initialMessages = contextProjector.project(
                profile.systemPrompt(), priorHistory, dynamicBlocks, userInput
        );

        return agentLoop.execute(
                profile,
                sessionId,
                runId,
                initialMessages,
                mainCallbacks,
                JournalMode.FULL,
                isCancelled,
                eventSink
        );
    }

    private List<ContextBlock> collectDynamicContexts(
            String sessionId,
            String runId,
            String userInput,
            List<String> kbIds
    ) {
        List<ContextBlock> blocks = new ArrayList<>();
        String kbNote = knowledgeTools.buildKnowledgeContextNote(kbIds);
        if (kbNote != null && !kbNote.isBlank()) {
            blocks.add(new ContextBlock("rag:kb", null, kbNote, 50));
        }

        ContextProvider.Request req = new ContextProvider.Request(sessionId, runId, userInput, Map.of());
        for (ContextProvider provider : contextProviders) {
            if (provider != null) {
                provider.provide(req).filter(ContextBlock::isPresent).ifPresent(blocks::add);
            }
        }
        return blocks;
    }
}
