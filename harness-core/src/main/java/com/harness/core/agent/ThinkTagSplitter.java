package com.harness.core.agent;

import java.util.function.Consumer;

/**
 * 流式 {@code <think>...</think>} 标签分拣器（纯 Java 状态机，无任何框架依赖）。
 *
 * <h3>为什么需要这个类？</h3>
 * <ul>
 *   <li>云端标准推理模型（如 DeepSeek 官方 / SiliconFlow）会把思考内容单独放在 JSON 的 {@code reasoning_content} 字段里，天然和正文分开；</li>
 *   <li>但很多本地模型（如 Ollama 跑的 qwen3 / deepseek-r1）会把思考直接混在正文里输出：
 *       {@code "<think>先查故宫坐标</think>好的，已为您定位故宫"}；</li>
 *   <li>在流式（SSE）输出时，网络分片可能会把标签从中间劈开，例如：
 *       第 1 片是 {@code "<thi"}，第 2 片是 {@code "nk>先查坐标</th"}，第 3 片是 {@code "ink>好的"}。</li>
 * </ul>
 *
 * <h3>它是怎么工作的？（把它想象成一个带拨片开关的分拣漏斗）</h3>
 * <ol>
 *   <li>{@code inThink = false}（默认）：流进来的字走 {@code onContent}（发给前端正文中打字机显示）；</li>
 *   <li>一旦在缓冲区里拼出了完整的 {@code "<think>"}：吃掉标签本身，把开关拨到 {@code inThink = true}，后面的字全部改走 {@code onThinking}（发给前端思考卡片）；</li>
 *   <li>一旦拼出了完整的 {@code "</think>"}：吃掉标签本身，把开关拨回 {@code inThink = false}，后面的字恢复走 {@code onContent}；</li>
 *   <li>如果缓冲区末尾出现了疑似“半截标签”（比如末尾是 {@code "<"} 或 {@code "<thi"}），暂时扣在 {@code pending} 里不发，等下一个分片来了拼齐再判断。</li>
 * </ol>
 */
public final class ThinkTagSplitter {

    private static final String OPEN_TAG = "<think>";
    private static final String CLOSE_TAG = "</think>";

    /** 当分拣出的文字属于“思考过程”时，回调这个函数 */
    private final Consumer<String> onThinking;
    /** 当分拣出的文字属于“正式回答正文”时，回调这个函数 */
    private final Consumer<String> onContent;

    /** 临时暂存区：用来拼接跨 chunk 被劈成两半的标签（平时几乎为空） */
    private final StringBuilder pending = new StringBuilder();
    /** 当前开关状态：true = 正在 <think> 内部；false = 在普通正文区 */
    private boolean inThink = false;

    ThinkTagSplitter(Consumer<String> onThinking, Consumer<String> onContent) {
        this.onThinking = onThinking;
        this.onContent = onContent;
    }

    /** 每收到大模型流式吐出的一小片文本（chunk），就喂进来 */
    void accept(String chunk) {
        pending.append(chunk);
        drain(false);
    }

    /** 流彻底结束时调用一次：把末尾暂存区里剩下的最后一点字符全部冲刷出去 */
    void flush() {
        drain(true);
    }

    /**
     * 同步场景工具方法：剥离文本中的 {@code <think>...</think>}（含未闭合截断标签），只返回干净正文。
     * 适用于上下文压缩摘要（ContextCompactor）与视觉模型识图分析（ToolMediaBridge）。
     */
    public static String stripThinkTags(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        if (!raw.contains(OPEN_TAG) && !raw.contains(CLOSE_TAG)) {
            return raw.trim();
        }
        StringBuilder clean = new StringBuilder(raw.length());
        ThinkTagSplitter splitter = new ThinkTagSplitter(ignored -> {}, clean::append);
        splitter.accept(raw);
        splitter.flush();
        return clean.toString().trim();
    }

    private void drain(boolean forceFlush) {
        while (!pending.isEmpty()) {
            // 当前在正文区就找 "<think>"，当前在思考区就找 "</think>"
            String targetTag = inThink ? CLOSE_TAG : OPEN_TAG;
            int idx = pending.indexOf(targetTag);

            // 情况 1：找到了完整标签！先把标签前面的文字按当前通道发出去，再删掉标签并翻转开关
            if (idx >= 0) {
                if (idx > 0) {
                    emitCurrent(pending.substring(0, idx));
                }
                pending.delete(0, idx + targetTag.length());
                inThink = !inThink;
                continue;
            }

            // 情况 2：流已经结束了（forceFlush=true），不用再等半截标签了，全部发出去清空
            if (forceFlush) {
                emitCurrent(pending.toString());
                pending.setLength(0);
                return;
            }

            // 情况 3：没找到完整标签，但流还没结束——检查末尾是否有几字符正好是标签的开头前缀（如 "<thi"）
            // 有的话只扣留这几个疑似半截标签的字符，前面的安全字符立刻发出去，不卡打字机实时性
            int keep = trailingPrefixLen(pending, targetTag);
            int emitLen = pending.length() - keep;
            if (emitLen > 0) {
                emitCurrent(pending.substring(0, emitLen));
                pending.delete(0, emitLen);
            }
            return;
        }
    }

    private void emitCurrent(String text) {
        if (!text.isEmpty()) {
            if (inThink) {
                onThinking.accept(text);
            } else {
                onContent.accept(text);
            }
        }
    }

    /**
     * 计算 buf 末尾最多有几个字符能和 tag 的开头对上。
     * 例如 tag="<think>"：
     * - buf="你好<thi"  -> 末尾 "<thi" 对上了 4 个字符，返回 4（先扣住这 4 个字等下一片）
     * - buf="你好世界"  -> 末尾跟 "<think>" 毫无关系，返回 0（全部立刻发走）
     */
    private int trailingPrefixLen(StringBuilder buf, String tag) {
        int maxCheck = Math.min(buf.length(), tag.length() - 1);
        for (int len = maxCheck; len >= 1; len--) {
            String tail = buf.substring(buf.length() - len);
            if (tag.startsWith(tail)) {
                return len;
            }
        }
        return 0;
    }
}
