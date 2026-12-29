package com.learning.ai.rag.repo;

import com.learning.ai.rag.entity.KbDocumentEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * 知识库文档 JPA 仓库。
 */
public interface KbDocumentRepository extends JpaRepository<KbDocumentEntity, String> {

    List<KbDocumentEntity> findByKbIdOrderByCreatedAtDesc(String kbId);
}
