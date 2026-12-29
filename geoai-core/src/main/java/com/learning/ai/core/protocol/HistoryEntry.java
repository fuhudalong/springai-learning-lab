package com.learning.ai.core.protocol;

import java.util.Map;

/**
 * core 层可见的只读历史事件记录（不暴露 host 层的 JPA Entity）。
 */
public record HistoryEntry(
        long seq,
        String runId,
        RunStatus runStatus,
        HistoryEventType eventType,
        String content,
        Map<String, Object> payload
) {
}
