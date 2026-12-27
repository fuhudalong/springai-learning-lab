package com.learning.ai.core.protocol;

import com.learning.ai.core.model.MapAction;
import com.learning.ai.core.scene.SceneState;

import java.util.Map;

/**
 * 会话事件历史与场景重放 SPI 接口（对标 ba/core/protocols/history.py）。
 *
 * 依赖倒置原则：
 * - core 只依赖本接口，不碰任何 JPA / Repository / 数据库事务注解；
 * - 由 host.session.SessionHistoryService 实现（每次 append 为短事务，绝不把长耗时 LLM 调用包进大事务）。
 */
public interface HistoryStore {

    long appendEvent(
            String sessionId,
            String runId,
            String runStatus,
            String eventType,
            String content,
            Map<String, Object> payload
    );

    long appendMapAction(String sessionId, String runId, MapAction action);

    SceneState rebuildSceneState(String sessionId);
}
