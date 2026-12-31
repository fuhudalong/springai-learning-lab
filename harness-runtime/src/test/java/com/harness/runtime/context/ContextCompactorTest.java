package com.harness.runtime.context;

import com.harness.core.context.CompactionModels.CompactionOutcome;
import com.harness.core.context.CompactionModels.ContextUsageSnapshot;
import com.harness.core.context.CompactionPlanner;
import com.harness.core.context.ContextProjector;
import com.harness.core.model.AgentEvent;
import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.core.model.RunStatus;
import com.harness.core.model.llm.ResolvedModel;
import com.harness.core.spi.HistoryStore;
import com.harness.core.spi.ModelProvider;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ContextCompactorTest {

    @Test
    void autoCompactionShouldSummarizeOlderTurnsKeepRecentVerbatimAndStayRollbackSafe() {
        InMemoryHistoryStore store = new InMemoryHistoryStore();
        String filler = "这是用于模拟长对话与详细分析输出的中文文本段落。".repeat(12);

        // 构造 6 轮完整对话（seq 1..12）
        for (int i = 1; i <= 6; i++) {
            store.appendEvent("s1", "r" + i, RunStatus.RUNNING, HistoryEventType.USER_MESSAGE,
                    "第 " + i + " 轮问题：" + filler, Map.of());
            store.appendEvent("s1", "r" + i, RunStatus.COMPLETED, HistoryEventType.FINAL,
                    "第 " + i + " 轮回答：" + filler, Map.of());
        }

        ContextProjector projector = new ContextProjector(6_000, 20, 4_000);
        CompactionPlanner planner = new CompactionPlanner(6_000);
        AtomicReference<String> usedRole = new AtomicReference<>();
        ChatModel fakeFastModel = prompt -> new ChatResponse(List.of(new Generation(
                new AssistantMessage("## 核心目标与约束\n完成前 4 轮架构方案讨论。\n## 已确认的事实与决策\n采用 8 模块分层。")
        )));
        ModelProvider provider = role -> {
            usedRole.set(role.name());
            return new ResolvedModel("fast-1", "qwen-fast", fakeFastModel);
        };

        ContextCompactor compactor = new ContextCompactor(provider, store, planner);
        List<AgentEvent> emitted = new ArrayList<>();

        CompactionOutcome outcome = compactor.compactIfNeeded("s1", "r7", store.loadHistory("s1"), 500, 2, emitted::add);

        assertTrue(outcome.compacted());
        assertEquals("FAST", usedRole.get());
        assertEquals(4, outcome.compactedTurns());
        assertEquals(2, outcome.keptRecentTurns());
        assertEquals(8L, outcome.compactedUpToSeq());
        assertTrue(outcome.savedTokens() > 0);
        assertEquals(1, emitted.size());
        assertEquals("compaction", emitted.get(0).type());
        assertNotNull(store.latestSummary);
        assertTrue(store.latestSummary.contains("8 模块分层"));

        // 精确口径检查：压缩报告的 afterTokens 必须与 inspectUsage 计算出的活跃 Token 数完全一致
        ContextUsageSnapshot usageAfterFirst = planner.inspectUsage(store.loadHistory("s1"), 4_500);
        assertEquals(usageAfterFirst.estimatedTokens(), outcome.afterTokens());

        // 投影检查：SystemMessage 纯静态 + 压缩锚点稳定前缀 + 仅保留第 5、6 轮原文 + 本轮输入
        List<Message> projected = projector.project("静态系统提示词", store.loadHistory("s1"), "第 7 轮新问题");
        assertInstanceOf(SystemMessage.class, projected.get(0));
        assertEquals("静态系统提示词", projected.get(0).getText());
        assertInstanceOf(UserMessage.class, projected.get(1));
        assertTrue(projected.get(1).getText().contains("前期对话压缩摘要"));
        assertTrue(projected.get(1).getText().contains("8 模块分层"));
        assertInstanceOf(AssistantMessage.class, projected.get(2));
        // 第 5、6 轮完整保留，第 1~4 轮不再重复出现
        String joinedRest = projected.subList(3, projected.size()).stream().map(Message::getText).reduce("", String::concat);
        assertFalse(joinedRest.contains("第 1 轮问题"));
        assertFalse(joinedRest.contains("第 4 轮问题"));
        assertTrue(joinedRest.contains("第 5 轮问题"));
        assertTrue(joinedRest.contains("第 6 轮问题"));
        assertTrue(joinedRest.contains("第 7 轮新问题"));

        // 水位快照检查
        ContextUsageSnapshot usage = planner.inspectUsage(store.loadHistory("s1"), 4_500);
        assertTrue(usage.hasCompaction());
        assertEquals(6, usage.totalCleanTurns());
        assertEquals(2, usage.uncompactedTurns());
        assertEquals(13L, usage.latestCompactionSeq());

        // 模拟线性撤回到压缩点之前（删除 seq > 10）：自动恢复第 1~5 轮完整原文，无损！
        List<HistoryEntry> rolledBack = store.loadHistory("s1").stream().filter(e -> e.seq() <= 10).toList();
        List<Message> afterRollback = projector.project("静态系统提示词", rolledBack, "撤回后的新问题");
        String joinedRollback = afterRollback.stream().map(Message::getText).reduce("", String::concat);
        assertFalse(joinedRollback.contains("前期对话压缩摘要"));
        assertTrue(joinedRollback.contains("第 1 轮问题"));
        assertTrue(joinedRollback.contains("第 5 轮问题"));
    }

    @Test
    void manualCompactionShouldSkipGracefullyWhenTurnsInsufficient() {
        InMemoryHistoryStore store = new InMemoryHistoryStore();
        store.appendEvent("s1", "r1", RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "你好", Map.of());
        store.appendEvent("s1", "r1", RunStatus.COMPLETED, HistoryEventType.FINAL, "你好，有什么可以帮您？", Map.of());

        CompactionPlanner planner = new CompactionPlanner();
        ContextCompactor compactor = new ContextCompactor(role -> {
            throw new AssertionError("轮次不足时不应调用大模型");
        }, store, planner);

        CompactionOutcome outcome = compactor.compactManually("s1", "cmp-1", store.loadHistory("s1"), 2, null);
        assertFalse(outcome.compacted());
        assertTrue(outcome.message().contains("轮次不足"));
    }

    @Test
    void compactorShouldStripThinkTagsFromReasoningModelFallbackAndSupportSecondCompaction() {
        InMemoryHistoryStore store = new InMemoryHistoryStore();
        for (int i = 1; i <= 4; i++) {
            store.appendEvent("s1", "r" + i, RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "问题 " + i, Map.of());
            store.appendEvent("s1", "r" + i, RunStatus.COMPLETED, HistoryEventType.FINAL, "回答 " + i, Map.of());
        }
        CompactionPlanner planner = new CompactionPlanner(6_000);
        AtomicReference<String> lastPromptText = new AtomicReference<>();
        ChatModel reasoningModel = prompt -> {
            lastPromptText.set(prompt.getInstructions().get(1).getText());
            return new ChatResponse(List.of(new Generation(new AssistantMessage(
                    "<think>内部推理草稿，绝对不能进入持久化摘要</think>\n## 核心目标与约束\n已整理前序轮次。"
            ))));
        };
        ContextCompactor compactor = new ContextCompactor(
                role -> new ResolvedModel("r1", "deepseek-r1", reasoningModel), store, planner
        );

        CompactionOutcome first = compactor.compactManually("s1", "cmp-1", store.loadHistory("s1"), 2, null);
        assertTrue(first.compacted());
        assertFalse(first.summary().contains("<think>"));
        assertFalse(first.summary().contains("内部推理草稿"));
        assertTrue(first.summary().contains("已整理前序轮次"));

        // 追加 2 轮后再做第二次增量压缩，验证旧摘要被喂给模型参与合并
        for (int i = 5; i <= 6; i++) {
            store.appendEvent("s1", "r" + i, RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "问题 " + i, Map.of());
            store.appendEvent("s1", "r" + i, RunStatus.COMPLETED, HistoryEventType.FINAL, "回答 " + i, Map.of());
        }
        CompactionOutcome second = compactor.compactManually("s1", "cmp-2", store.loadHistory("s1"), 2, null);
        assertTrue(second.compacted());
        assertTrue(lastPromptText.get().contains("已有前期压缩摘要"));
        assertTrue(lastPromptText.get().contains("已整理前序轮次"));
    }

    private static final class InMemoryHistoryStore implements HistoryStore {
        private final List<HistoryEntry> entries = new ArrayList<>();
        private long seq = 0;
        String latestSummary;

        @Override
        public long appendEvent(String sessionId, String runId, RunStatus runStatus, HistoryEventType eventType, String content, Map<String, Object> payload) {
            seq++;
            entries.add(new HistoryEntry(seq, runId, runStatus, eventType, content, payload));
            return seq;
        }

        @Override
        public List<HistoryEntry> loadHistory(String sessionId) {
            return List.copyOf(entries);
        }

        @Override
        public void updateSummary(String sessionId, String summary) {
            this.latestSummary = summary;
        }
    }
}
