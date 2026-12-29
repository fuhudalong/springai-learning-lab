package com.harness.runtime.session.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * chat_session 表的 Spring Data JPA 仓储。
 */
public interface ChatSessionRepository extends JpaRepository<ChatSessionEntity, String> {

    /**
     * 按最近更新时间倒序查询所有会话（用于前端左侧会话下拉/列表展示，刚聊过的排最前面）。
     */
    List<ChatSessionEntity> findAllByOrderByUpdatedAtDesc();
}
