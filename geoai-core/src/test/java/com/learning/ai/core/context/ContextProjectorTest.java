package com.learning.ai.core.context;

import com.learning.ai.core.protocol.HistoryEntry;
import com.learning.ai.core.protocol.HistoryEventType;
import com.learning.ai.core.protocol.RunStatus;
import com.learning.ai.core.scene.ScenePatch;
import com.learning.ai.core.scene.SceneState;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ContextProjector 纯单元测试（验证 KV Cache 静态前缀不变、脏轮次隔离、近期工具摘要、Token 预算裁剪与循环内折叠）。
 */
class ContextProjectorTest {

    @Test
    void systemMessageRemainsStrictlyStaticWhileDynamicContextAttachesToCurrentTurn() {
        ContextProjector projector = new ContextProjector();
        String staticPrompt = "你是 GeoAI 智能体。";

        SceneState scene1 = SceneState.empty();
        List<Message> turn1 = projector.project(staticPrompt, List.of(), scene1, "<kb>库A</kb>", "飞去北京");

        SceneState scene2 = SceneState.replay(List.of(
                ScenePatch.upsert("m-1", "geo.marker", "layer-default", "北京", "coord=(116.4,39.9)", Map.of("lng", 116.4, "lat", 39.9))
        ));
        List<Message> turn2 = projector.project(staticPrompt, List.of(), scene2, "<kb>库B</kb>", "再标上海");

        // SystemMessage 跨轮次一字不变，确保 Prompt Prefix KV Cache 命中
        assertEquals(staticPrompt, turn1.get(0).getText());
        assertEquals(turn1.get(0).getText(), turn2.get(0).getText());

        // 动态 SceneState 与 @知识库 附着在最后一条 UserMessage 的 <turn_context> 内
        String latestUser = turn2.get(turn2.size() - 1).getText();
        assertTrue(latestUser.contains("<turn_context>"));
        assertTrue(latestUser.contains("北京"));
        assertTrue(latestUser.contains("<kb>库B</kb>"));
        assertTrue(latestUser.endsWith("再标上海"));
    }

    @Test
    void isolatesFailedRunsAnnotatesCancelledRunsAndKeepsRecentToolDigests() {
        ContextProjector projector = new ContextProjector();
        List<HistoryEntry> history = List.of(
                // Turn 1: 正常完成，含工具执行要点与 updatePlan（应忽略 updatePlan）
                new HistoryEntry(1, "r1", RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "查故宫坐标", Map.of()),
                new HistoryEntry(2, "r1", RunStatus.RUNNING, HistoryEventType.TOOL_RESULT, "updatePlan: 已更新", Map.of("tool", "updatePlan")),
                new HistoryEntry(3, "r1", RunStatus.RUNNING, HistoryEventType.TOOL_RESULT, "geocode: 故宫 (116.3970, 39.9163)", Map.of("tool", "geocode")),
                new HistoryEntry(4, "r1", RunStatus.COMPLETED, HistoryEventType.FINAL, "故宫坐标是 116.3970, 39.9163。", Map.of()),

                // Turn 2: 429 崩溃失败 -> 必须整轮丢弃，绝不喂给模型
                new HistoryEntry(5, "r2", RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "画进攻箭头", Map.of()),
                new HistoryEntry(6, "r2", RunStatus.FAILED, HistoryEventType.FINAL, "执行异常中止：429 Too Many Requests", Map.of()),

                // Turn 3: 用户中途点击停止 -> 保留用户提问并用结构化中断说明替换
                new HistoryEntry(7, "r3", RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "生成全国态势图", Map.of()),
                new HistoryEntry(8, "r3", RunStatus.CANCELLED, HistoryEventType.FINAL, "任务已取消。", Map.of())
        );

        List<Message> projected = projector.project("SYS", history, SceneState.empty(), "往东移一点");

        // 结构：System(0) + Turn1(User1, Asst2) + Turn3(User3, Asst4) + CurrentUser(5)
        assertEquals(6, projected.size());
        assertInstanceOf(SystemMessage.class, projected.get(0));
        assertInstanceOf(UserMessage.class, projected.get(1));
        assertInstanceOf(AssistantMessage.class, projected.get(2));
        assertInstanceOf(UserMessage.class, projected.get(3));
        assertInstanceOf(AssistantMessage.class, projected.get(4));
        assertInstanceOf(UserMessage.class, projected.get(5));

        // 验证 Turn 1 带上了 geocode 摘要，但过滤了 updatePlan
        String turn1Asst = projected.get(2).getText();
        assertTrue(turn1Asst.contains("geocode: 故宫 (116.3970, 39.9163)"));
        assertFalse(turn1Asst.contains("updatePlan"));

        // 验证 Turn 2 崩溃轮已被彻底清除
        String allText = projected.stream().map(Message::getText).reduce("", String::concat);
        assertFalse(allText.contains("429 Too Many Requests"));
        assertFalse(allText.contains("画进攻箭头"));

        // 验证 Turn 3 取消轮已转为清晰语义标注
        assertTrue(projected.get(4).getText().contains("中途停止"));
    }

    @Test
    void trimsHistoryByTokenBudgetKeepingCompleteTurns() {
        // 设定较小预算（400 tokens），放入 5 轮各约 200 tokens 的对话
        ContextProjector projector = new ContextProjector(400, 20, 4000);
        List<HistoryEntry> history = new ArrayList<>();
        String longBody = "这是一段用于测试上下文窗口预算裁剪的较长中文地理分析内容。".repeat(8);
        long seq = 1;
        for (int t = 1; t <= 5; t++) {
            history.add(new HistoryEntry(seq++, "r" + t, RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "第" + t + "轮提问：" + longBody, Map.of()));
            history.add(new HistoryEntry(seq++, "r" + t, RunStatus.COMPLETED, HistoryEventType.FINAL, "第" + t + "轮回答：" + longBody, Map.of()));
        }

        List<Message> projected = projector.project("SYS", history, SceneState.empty(), "最新问题");

        // 1. 总消息数必为 偶数（System + 2*K + CurrentUser），保证完整 Turn 不被腰斩
        assertEquals(0, projected.size() % 2);
        // 2. 至少保留最近第 5 轮，且更早的第 1 轮应被裁剪掉并在 <turn_context> 提示
        String allText = projected.stream().map(Message::getText).reduce("", String::concat);
        assertTrue(allText.contains("第5轮提问"));
        assertFalse(allText.contains("第1轮提问"));
        assertTrue(projected.get(projected.size() - 1).getText().contains("历史对话已因上下文预算省略"));
    }

    @Test
    void foldsStaleOversizedToolOutputsWhileKeepingRecentTwoStepsVerbatim() {
        ContextProjector projector = new ContextProjector();
        String bigPayload = "检索切片详细正文内容。".repeat(120); // > 1000 chars

        ToolResponseMessage step1 = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("c1", "searchKnowledge", bigPayload)))
                .build();
        ToolResponseMessage step2 = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("c2", "searchKnowledge", bigPayload)))
                .build();
        ToolResponseMessage step3 = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("c3", "searchKnowledge", bigPayload)))
                .build();

        List<Message> inLoop = List.of(
                new SystemMessage("SYS"),
                new UserMessage("查资料"),
                step1,
                step2,
                step3
        );

        List<Message> folded = projector.foldStaleToolOutputs(inLoop, 2);

        String r1 = ((ToolResponseMessage) folded.get(2)).getResponses().get(0).responseData();
        String r2 = ((ToolResponseMessage) folded.get(3)).getResponses().get(0).responseData();
        String r3 = ((ToolResponseMessage) folded.get(4)).getResponses().get(0).responseData();

        // step1（2 步之前）应被折叠，step2 和 step3 原样保留
        assertTrue(r1.contains("早期步骤工具输出已自动折叠"));
        assertTrue(r1.length() < 450);
        assertEquals(bigPayload, r2);
        assertEquals(bigPayload, r3);
    }
}
