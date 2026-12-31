package com.harness.core.spi;

import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.core.model.RunStatus;

import java.util.List;
import java.util.Map;

/**
 * core 层定义的纯通用运行历史持久化 SPI（对标 ba/core/protocols/history.py）。
 *
 * 依赖倒置原则：
 * - core 只负责定义“追加运行事件、读取线性历史”的契约，不承载任何特定领域状态；
 * - 具体怎么落 PostgreSQL、用 JPA 还是内存 Map，全由 host 层（SessionHistoryService）实现。
 */
public interface HistoryStore {

    long appendEvent(
            String sessionId,
            String runId,
            RunStatus runStatus,
            HistoryEventType eventType,
            String content,
            Map<String, Object> payload
    );

    /**
     * 按 seq 升序加载指定会话的线性历史事件，供 ContextProjector 投影上下文（单一真相源）。
     */
    List<HistoryEntry> loadHistory(String sessionId);

    /**
     * 同步更新会话主表（chat_session.summary）中的最新压缩摘要缓存（可选能力，默认空实现保持向后兼容）。
     */
    default void updateSummary(String sessionId, String summary) {
    }
}
