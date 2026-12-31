package com.harness.core.context;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 单轮多步循环内的内存防爆协作者（包级私有，借鉴 ba Inline Archive 思想）。
 *
 * <p>单一职责：
 * 1) 对单次超长工具返回做硬截断保护；
 * 2) 在多步循环中自动折叠 2 步之前的超长工具响应与旧图像附件，只压缩发给下一步模型的内存视图，不改数据库原日志。</p>
 */
final class InLoopOutputFolder {

    private static final int FOLD_TOOL_OUTPUT_THRESHOLD = 800;
    private static final int FOLD_TOOL_OUTPUT_HEAD_CHARS = 300;

    private InLoopOutputFolder() {
    }

    /** 单次工具输出硬截断保护 */
    static String truncateToolOutput(String raw, int maxToolOutputChars) {
        if (raw == null || raw.length() <= maxToolOutputChars) {
            return raw == null ? "" : raw;
        }
        int omitted = raw.length() - maxToolOutputChars;
        return raw.substring(0, maxToolOutputChars)
                + "\n...[已截断，共省略 " + omitted + " 字符；请缩小查询范围或按需分步查询]";
    }

    /**
     * 折叠超过 {@code keepRecentToolTurns} 步之前的早期工具长响应与旧多模态图像附件。
     */
    static List<Message> foldStaleToolOutputs(List<Message> messages, int keepRecentToolTurns) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        int safeKeep = Math.max(1, keepRecentToolTurns);
        List<Integer> toolMsgIndices = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) instanceof ToolResponseMessage) {
                toolMsgIndices.add(i);
            }
        }
        if (toolMsgIndices.size() <= safeKeep) {
            return messages;
        }

        int foldUpTo = toolMsgIndices.get(toolMsgIndices.size() - safeKeep - 1);
        int lastIdx = messages.size() - 1;
        List<Message> out = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            if (i <= foldUpTo && msg instanceof ToolResponseMessage trm) {
                out.add(foldToolResponseMessage(trm));
            } else if (i <= foldUpTo + 1 && i < lastIdx && msg instanceof UserMessage um
                    && um.getMedia() != null && !um.getMedia().isEmpty()) {
                // 早期步骤附带的实时图像不再随每步重复发送，防爆视觉 Token 与多图限制
                String baseText = um.getText() != null ? um.getText() : "";
                out.add(new UserMessage(baseText + "\n[早期步骤附带的 " + um.getMedia().size()
                        + " 张图像已自动折叠释放，如需再次查看请重新截屏]"));
            } else {
                out.add(msg);
            }
        }
        return out;
    }

    private static ToolResponseMessage foldToolResponseMessage(ToolResponseMessage original) {
        boolean changed = false;
        List<ToolResponseMessage.ToolResponse> next = new ArrayList<>(original.getResponses().size());
        for (ToolResponseMessage.ToolResponse resp : original.getResponses()) {
            String data = resp.responseData();
            if (data != null && data.length() > FOLD_TOOL_OUTPUT_THRESHOLD) {
                int omitted = data.length() - FOLD_TOOL_OUTPUT_HEAD_CHARS;
                String folded = data.substring(0, FOLD_TOOL_OUTPUT_HEAD_CHARS)
                        + "\n...[早期步骤工具输出已自动折叠，省略 " + omitted + " 字符；如需原文请按需重新查询]";
                next.add(new ToolResponseMessage.ToolResponse(resp.id(), resp.name(), folded));
                changed = true;
            } else {
                next.add(resp);
            }
        }
        return changed ? ToolResponseMessage.builder().responses(next).build() : original;
    }
}
