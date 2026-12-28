package com.learning.ai.rag.repo;

import com.learning.ai.rag.entity.KbChunkEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * 知识库切片与 pgvector 向量检索仓库。
 *
 * <p>常规列表查询走 Spring Data JPA 方法名派生；
 * 涉及 PostgreSQL {@code vector(1024)} 类型强转（{@code CAST(:vec AS vector)}）
 * 与 {@code <=>} 余弦距离操作符的两条语句，收口为原生 SQL {@code @Query}。</p>
 */
public interface KbChunkRepository extends JpaRepository<KbChunkEntity, Long> {

    List<KbChunkEntity> findByDocIdOrderByChunkIndexAsc(String docId);

    interface ChunkHitRow {
        Long getChunkId();
        String getKbId();
        String getKbName();
        String getDocId();
        String getDocTitle();
        String getHeading();
        String getContent();
        Double getScore();
    }

    @Modifying
    @Query(value = """
            INSERT INTO kb_chunk (kb_id, doc_id, chunk_index, heading, content, embedding)
            VALUES (:kbId, :docId, :chunkIndex, :heading, :content, CAST(:embedding AS vector))
            """, nativeQuery = true)
    void insertWithVector(
            @Param("kbId") String kbId,
            @Param("docId") String docId,
            @Param("chunkIndex") int chunkIndex,
            @Param("heading") String heading,
            @Param("content") String content,
            @Param("embedding") String embedding
    );

    /**
     * 全库余弦相似度 Top-K 召回（WHERE d.status = 'ready' 前置过滤在 LIMIT 之前执行）。
     */
    @Query(value = """
            SELECT c.id AS chunkId,
                   c.kb_id AS kbId,
                   col.name AS kbName,
                   c.doc_id AS docId,
                   d.title AS docTitle,
                   c.heading AS heading,
                   c.content AS content,
                   (1 - (c.embedding <=> CAST(:queryVec AS vector))) AS score
            FROM kb_chunk c
            JOIN kb_document d ON d.id = c.doc_id
            JOIN kb_collection col ON col.id = c.kb_id
            WHERE d.status = 'ready'
            ORDER BY c.embedding <=> CAST(:queryVec AS vector) ASC
            LIMIT :topK
            """, nativeQuery = true)
    List<ChunkHitRow> searchAll(@Param("queryVec") String queryVec, @Param("topK") int topK);

    /**
     * 限定知识库范围的余弦相似度 Top-K 召回（kb_id IN 过滤在 LIMIT 之前下推，防滤空）。
     */
    @Query(value = """
            SELECT c.id AS chunkId,
                   c.kb_id AS kbId,
                   col.name AS kbName,
                   c.doc_id AS docId,
                   d.title AS docTitle,
                   c.heading AS heading,
                   c.content AS content,
                   (1 - (c.embedding <=> CAST(:queryVec AS vector))) AS score
            FROM kb_chunk c
            JOIN kb_document d ON d.id = c.doc_id
            JOIN kb_collection col ON col.id = c.kb_id
            WHERE d.status = 'ready'
              AND c.kb_id IN (:kbIds)
            ORDER BY c.embedding <=> CAST(:queryVec AS vector) ASC
            LIMIT :topK
            """, nativeQuery = true)
    List<ChunkHitRow> searchInKbs(
            @Param("queryVec") String queryVec,
            @Param("kbIds") List<String> kbIds,
            @Param("topK") int topK
    );
}
