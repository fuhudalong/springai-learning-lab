package com.harness.core.context;

import com.harness.core.model.ContextBlock;

import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.core.model.RunStatus;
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
 * ContextProjector 纯通用单元测试（验证 KV Cache 静态前缀不变、ContextBlock 优先级排序、脏轮次隔离、Token 预算裁剪与循环内折叠）。
 */
class ContextProjectorTest {

    @Test
    void systemMessageRemainsStrictlyStaticWhileDynamicBlocksAttachInPriorityOrder() {
        ContextProjector projector = new ContextProjector();
        String staticPrompt = "你是通用智能体助手。";

        List<Message> turn1 = projector.project(
                staticPrompt,
                List.of(),
                List.of(new ContextBlock("rag:kb", "知识库", "<kb>库A</kb>", 50)),
                "查一下部署规范"
        );

        List<Message> turn2 = projector.project(
                staticPrompt,
                List.of(),
                List.of(
                        new ContextBlock("rag:kb", "知识库", "<kb>库B</kb>", 50),
                        new ContextBlock("mcp:workspace", "外部工作区实时状态", "工作区已连接 2 个资源", 10)
                ),
                "继续分析"
        );

        // SystemMessage 跨轮次一字不变，确保 Prompt Prefix KV Cache 命中
        assertEquals(staticPrompt, turn1.get(0).getText());
        assertEquals(turn1.get(0).getText(), turn2.get(0).getText());

        // 动态 ContextBlock 按 priority 升序附着在最后一条 UserMessage 的 <turn_context> 内
        String latestUser = turn2.get(turn2.size() - 1).getText();
        assertTrue(latestUser.contains("<turn_context>"));
        int wsIdx = latestUser.indexOf("外部工作区实时状态");
        int kbIdx = latestUser.indexOf("<kb>库B</kb>");
        assertTrue(wsIdx > 0 && kbIdx > wsIdx, "priority 更小的块应排在前面");
        assertTrue(latestUser.endsWith("继续分析"));
    }

    @Test
    void isolatesFailedRunsAnnotatesCancelledRunsAndKeepsRecentToolDigests() {
        ContextProjector projector = new ContextProjector();
        List<HistoryEntry> history = List.of(
                // Turn 1: 正常完成，含工具执行要点与 updatePlan（应忽略 updatePlan）
                new HistoryEntry(1, "r1", RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "检索发布流程", Map.of()),
                new HistoryEntry(2, "r1", RunStatus.RUNNING, HistoryEventType.TOOL_RESULT, "updatePlan: 已更新", Map.of("tool", "updatePlan")),
                new HistoryEntry(3, "r1", RunStatus.RUNNING, HistoryEventType.TOOL_RESULT, "searchKnowledge: 命中《发布规范》第 3 节", Map.of("tool", "searchKnowledge")),
                new HistoryEntry(4, "r1", RunStatus.COMPLETED, HistoryEventType.FINAL, "发布流程包含打包、灰度与验收三步。", Map.of()),

                // Turn 2: 429 崩溃失败 -> 必须整轮丢弃，绝不喂给模型
                new HistoryEntry(5, "r2", RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "生成压测脚本", Map.of()),
                new HistoryEntry(6, "r2", RunStatus.FAILED, HistoryEventType.FINAL, "执行异常中止：429 Too Many Requests", Map.of()),

                // Turn 3: 用户中途点击停止 -> 保留用户提问并用结构化中断说明替换
                new HistoryEntry(7, "r3", RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "生成全量报告", Map.of()),
                new HistoryEntry(8, "r3", RunStatus.CANCELLED, HistoryEventType.FINAL, "任务已取消。", Map.of())
        );

        List<Message> projected = projector.project("SYS", history, "补一下回滚步骤");

        // 结构：System(0) + Turn1(User1, Asst2) + Turn3(User3, Asst4) + CurrentUser(5)
        assertEquals(6, projected.size());
        assertInstanceOf(SystemMessage.class, projected.get(0));
        assertInstanceOf(UserMessage.class, projected.get(1));
        assertInstanceOf(AssistantMessage.class, projected.get(2));
        assertInstanceOf(UserMessage.class, projected.get(3));
        assertInstanceOf(AssistantMessage.class, projected.get(4));
        assertInstanceOf(UserMessage.class, projected.get(5));

        // 验证 Turn 1 带上了工具摘要，但过滤了 updatePlan
        String turn1Asst = projected.get(2).getText();
        assertTrue(turn1Asst.contains("searchKnowledge: 命中《发布规范》第 3 节"));
        assertFalse(turn1Asst.contains("updatePlan"));

        // 验证 Turn 2 崩溃轮已被彻底清除
        String allText = projected.stream().map(Message::getText).reduce("", String::concat);
        assertFalse(allText.contains("429 Too Many Requests"));
        assertFalse(allText.contains("生成压测脚本"));

        // 验证 Turn 3 取消轮已转为清晰语义标注
        assertTrue(projected.get(4).getText().contains("中途停止"));
    }

    @Test
    void trimsHistoryByTokenBudgetKeepingCompleteTurns() {
        ContextProjector projector = new ContextProjector(400, 20, 4000);
        List<HistoryEntry> history = new ArrayList<>();
        String longBody = "这是一段用于测试上下文窗口预算裁剪的较长中文技术分析内容。".repeat(8);
        long seq = 1;
        for (int t = 1; t <= 5; t++) {
            history.add(new HistoryEntry(seq++, "r" + t, RunStatus.RUNNING, HistoryEventType.USER_MESSAGE, "第" + t + "轮提问：" + longBody, Map.of()));
            history.add(new HistoryEntry(seq++, "r" + t, RunStatus.COMPLETED, HistoryEventType.FINAL, "第" + t + "轮回答：" + longBody, Map.of()));
        }

        List<Message> projected = projector.project("SYS", history, "最新问题");

        assertEquals(0, projected.size() % 2);
        String allText = projected.stream().map(Message::getText).reduce("", String::concat);
        assertTrue(allText.contains("第5轮提问"));
        assertFalse(allText.contains("第1轮提问"));
        assertTrue(projected.get(projected.size() - 1).getText().contains("历史对话已因上下文预算省略"));
    }

    @Test
    void foldsStaleOversizedToolOutputsWhileKeepingRecentTwoStepsVerbatim() {
        ContextProjector projector = new ContextProjector();
        String bigPayload = "检索切片详细正文内容。".repeat(120);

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

        assertTrue(r1.contains("早期步骤工具输出已自动折叠"));
        assertTrue(r1.length() < 450);
        assertEquals(bigPayload, r2);
        assertEquals(bigPayload, r3);
    }
}
