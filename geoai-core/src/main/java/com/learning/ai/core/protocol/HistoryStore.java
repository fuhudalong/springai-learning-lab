package com.learning.ai.core.protocol;

import com.learning.ai.core.model.MapAction;
import com.learning.ai.core.scene.SceneState;

import java.util.List;
import java.util.Map;

/**
 * core 层定义的历史与场景持久化 SPI（对标 ba/core/protocols/history.py）。
 *
 * 依赖倒置原则：
 * - core 只负责定义“记录事件、读取历史、重放场景”的契约；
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

    long appendMapAction(String sessionId, String runId, MapAction action);

    /**
     * 按 seq 升序加载指定会话的线性历史事件，供 ContextProjector 投影上下文（单一真相源）。
     */
    List<HistoryEntry> loadHistory(String sessionId);

    SceneState rebuildSceneState(String sessionId);
}
