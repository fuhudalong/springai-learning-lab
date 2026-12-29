package com.learning.ai.rag.repo;

import com.learning.ai.rag.entity.KbCollectionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 知识库集合 JPA 仓库。
 */
public interface KbCollectionRepository extends JpaRepository<KbCollectionEntity, String> {

    interface CollectionStatsRow {
        String getId();
        String getName();
        String getDescription();
        OffsetDateTime getCreatedAt();
        OffsetDateTime getUpdatedAt();
        long getDocumentCount();
        long getChunkCount();
    }

    @Query("""
            SELECT c.id AS id, c.name AS name, c.description AS description,
                   c.createdAt AS createdAt, c.updatedAt AS updatedAt,
                   COUNT(d.id) AS documentCount,
                   COALESCE(SUM(CASE WHEN d.status = 'ready' THEN d.chunkCount ELSE 0 END), 0) AS chunkCount
            FROM KbCollectionEntity c
            LEFT JOIN KbDocumentEntity d ON d.kbId = c.id
            GROUP BY c.id, c.name, c.description, c.createdAt, c.updatedAt
            ORDER BY c.createdAt DESC
            """)
    List<CollectionStatsRow> findAllWithStats();

    @Query("""
            SELECT c.id AS id, c.name AS name, c.description AS description,
                   c.createdAt AS createdAt, c.updatedAt AS updatedAt,
                   COUNT(d.id) AS documentCount,
                   COALESCE(SUM(CASE WHEN d.status = 'ready' THEN d.chunkCount ELSE 0 END), 0) AS chunkCount
            FROM KbCollectionEntity c
            LEFT JOIN KbDocumentEntity d ON d.kbId = c.id
            WHERE c.id = :kbId
            GROUP BY c.id, c.name, c.description, c.createdAt, c.updatedAt
            """)
    Optional<CollectionStatsRow> findWithStatsById(@Param("kbId") String kbId);

    @Modifying
    @Query("UPDATE KbCollectionEntity c SET c.updatedAt = :now WHERE c.id = :kbId")
    void touchUpdatedAt(@Param("kbId") String kbId, @Param("now") OffsetDateTime now);
}
