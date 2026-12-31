package com.harness.runtime.orchestrator;

import com.harness.core.agent.AgentLoop;
import com.harness.core.agent.AgentProfile;
import com.harness.core.agent.JournalMode;
import com.harness.core.context.CompactionModels.CompactionOutcome;
import com.harness.core.context.ContextProjector;
import com.harness.runtime.context.ContextCompactor;
import com.harness.core.model.AgentEvent;
import com.harness.core.model.AgentRunResult;
import com.harness.core.model.ContextBlock;
import com.harness.core.model.ContextRef;
import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.core.model.llm.ModelRole;
import com.harness.core.model.RunStatus;
import com.harness.core.spi.ContextProvider;
import com.harness.core.spi.HistoryStore;
import com.harness.core.spi.ToolApproval;
import com.harness.core.spi.ToolRegistry;
import com.harness.runtime.config.CompactionProperties;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 纯通用 Agent 宿主编排器（彻底零业务领域参数：工具全走 {@link ToolRegistry}，动态上下文切片全走强类型 {@link ContextRef} + {@link ContextProvider}）。
 */
@Component
public class AgentOrchestrator {

    public static final int DEFAULT_MAX_STEPS = 6;

    private static final String DEFAULT_SYSTEM_PROMPT = """
            你是通用智能体助手。
            1. 普通问答直接用简洁准确的中文回复，不要调用无关工具。
            2. 需要调用工具获取信息或执行操作时，必须直接发起真实 Tool Call；严禁在正文里输出伪造的工具调用 JSON 或虚构工具结果。
            3. 遇到 3 步以上的复杂多阶段任务时，先调用 updatePlan 列出清晰步骤，并在推进过程中及时更新状态。
            4. 当上下文中提示存在相关知识库、已接入的外部 MCP 服务器或外部资源时，按需调用对应工具检索或操作；回答时注明引用来源，查不到就如实说明，严禁编造。
            5. 工作区与沙盒纪律：所有代码、数据与产出文件保存在 /workspace；查看文本文件优先使用 Read/Grep/ListDir 而非 Bash；严禁用 Write 写入 .docx/.xlsx/.pdf 等二进制扩展名，应使用 Bash 运行 Python 库生成真实文件。
            6. 所有工具执行完毕后，用结构清晰、简洁的中文总结结果，并注明关键产出文件的相对路径或关键操作结果。
            """;

    private final AgentLoop agentLoop;
    private final HistoryStore historyStore;
    private final ContextProjector contextProjector;
    private final ContextCompactor contextCompactor;
    private final CompactionProperties compactionProperties;
    private final ToolRegistry toolRegistry;
    private final ToolApproval toolApproval;
    private final List<ContextProvider> contextProviders;

    public AgentOrchestrator(
            AgentLoop agentLoop,
            HistoryStore historyStore,
            ContextProjector contextProjector,
            ObjectProvider<ContextCompactor> contextCompactorProvider,
            ObjectProvider<CompactionProperties> compactionPropertiesProvider,
            ToolRegistry toolRegistry,
            ObjectProvider<ToolApproval> toolApprovalProvider,
            List<ContextProvider> contextProviders
    ) {
        this.agentLoop = agentLoop;
        this.historyStore = historyStore;
        this.contextProjector = contextProjector;
        this.contextCompactor = contextCompactorProvider != null ? contextCompactorProvider.getIfAvailable() : null;
        this.compactionProperties = compactionPropertiesProvider != null
                ? compactionPropertiesProvider.getIfAvailable(CompactionProperties::new)
                : new CompactionProperties();
        this.toolRegistry = toolRegistry;
        this.toolApproval = toolApprovalProvider != null
                ? toolApprovalProvider.getIfAvailable(ToolApproval::allowAll)
                : ToolApproval.allowAll();
        this.contextProviders = contextProviders != null ? List.copyOf(contextProviders) : List.of();
    }

    public AgentRunResult run(
            String sessionId,
            String runId,
            String userInput,
            int maxSteps,
            String modelEndpointId,
            String thinkingLevel,
            List<ContextRef> contextRefs,
            BooleanSupplier isCancelled,
            Consumer<AgentEvent> eventSink
    ) {
        // 1. 读取唯一历史真相，并在追加本轮 USER_MESSAGE 之前执行高水位自动压缩（确保 COMPACTION 事件序号早于本轮对话）
        List<HistoryEntry> priorHistory = historyStore.loadHistory(sessionId);
        if (contextCompactor != null && compactionProperties.isEnabled()) {
            CompactionOutcome outcome = contextCompactor.compactIfNeeded(
                    sessionId,
                    runId,
                    priorHistory,
                    compactionProperties.getTriggerTokens(),
                    compactionProperties.getKeepRecentTurns(),
                    eventSink
            );
            if (outcome.compacted()) {
                priorHistory = historyStore.loadHistory(sessionId);
            }
        }

        // 2. 记录本轮用户原始输入
        historyStore.appendEvent(sessionId, runId, RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, userInput, Map.of());

        // 3. 通过全部已注册 ContextProvider 插件收集轻量动态上下文切片（知识库 / 沙盒工作区 / MCP 目录与资源）
        List<ContextBlock> dynamicBlocks = collectDynamicContexts(sessionId, runId, userInput, contextRefs);

        // 4. 构造纯静态 SystemMessage + 压缩摘要锚点（若有）+ 动静分离消息列表，交由 AgentLoop 驱动统一 ToolRegistry
        AgentProfile profile = new AgentProfile(
                "main", ModelRole.SMART, DEFAULT_SYSTEM_PROMPT, maxSteps, modelEndpointId, thinkingLevel
        );
        List<Message> initialMessages = contextProjector.project(
                profile.systemPrompt(), priorHistory, dynamicBlocks, userInput
        );

        return agentLoop.execute(
                profile,
                sessionId,
                runId,
                initialMessages,
                toolRegistry,
                toolApproval,
                JournalMode.FULL,
                isCancelled,
                eventSink
        );
    }

    private List<ContextBlock> collectDynamicContexts(
            String sessionId,
            String runId,
            String userInput,
            List<ContextRef> contextRefs
    ) {
        List<ContextBlock> blocks = new ArrayList<>();
        ContextProvider.Request req = new ContextProvider.Request(sessionId, runId, userInput, contextRefs);
        for (ContextProvider provider : contextProviders) {
            if (provider != null) {
                provider.provide(req).filter(ContextBlock::isPresent).ifPresent(blocks::add);
            }
        }
        return blocks;
    }
}
