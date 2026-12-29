package com.harness.runtime.session.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * agent_history 表的 Spring Data JPA 仓储（线性事件日志读写与撤回）。
 */
public interface AgentHistoryRepository extends JpaRepository<AgentHistoryEntity, String> {

    /**
     * 按线性序号 seq 升序查询指定会话的全部历史事件（用于页面刷新恢复对话与重放地球场景）。
     */
    List<AgentHistoryEntity> findBySessionIdOrderBySeqAsc(String sessionId);

    /**
     * 查询指定会话当前最大的事件序号 seq；如果该会话尚无任何记录，返回 0。
     */
    @Query("SELECT COALESCE(MAX(h.seq), 0) FROM AgentHistoryEntity h WHERE h.sessionId = :sessionId")
    long findMaxSeqBySessionId(@Param("sessionId") String sessionId);

    /**
     * 线性撤回：删除指定会话中序号严格大于 targetSeq 的所有后续事件（对话与地图动作同步回退到第 targetSeq 步）。
     * 注：@Modifying 必须在 @Transactional 事务中调用。
     */
    @Modifying
    @Query("DELETE FROM AgentHistoryEntity h WHERE h.sessionId = :sessionId AND h.seq > :targetSeq")
    int deleteBySessionIdAndSeqGreaterThan(@Param("sessionId") String sessionId, @Param("targetSeq") long targetSeq);
}
