package com.learning.ai.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 独立 RAG 知识库服务（多库管理 + 切片向量化入库 + pgvector 余弦相似度召回）。
 *
 * <p>设计要点：
 * 1. 使用 JdbcTemplate 直接操作 pgvector 的 {@code ?::vector} 与 {@code <=>} 余弦距离操作符，零额外 ORM 依赖；
 * 2. 外部 Embedding HTTP 请求放在数据库事务外执行，避免慢网络请求长时间占住连接池；
 * 3. 检索时在 ORDER BY ... LIMIT 之前完成 {@code d.status = 'ready'} 与 {@code kb_id IN (...)} 前置过滤（防滤空）。</p>
 */
@Service
public class KnowledgeBaseService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseService.class);
    private static final int EXPECTED_VECTOR_DIM = 1024;
    private static final int EMBED_BATCH_SIZE = 16;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final EmbeddingProvider embeddingProvider;
    private final TextChunker chunker = new TextChunker();

    public KnowledgeBaseService(
            JdbcTemplate jdbc,
            TransactionTemplate transactionTemplate,
            EmbeddingProvider embeddingProvider
    ) {
        this.jdbc = jdbc;
        this.transactionTemplate = transactionTemplate;
        this.embeddingProvider = embeddingProvider;
    }

    // ==================== 1. 知识库集合 CRUD ====================

    public List<KbCollectionView> listCollections() {
        return jdbc.query("""
                SELECT c.id, c.name, c.description, c.created_at, c.updated_at,
                       COUNT(DISTINCT d.id) AS doc_count,
                       COALESCE(SUM(CASE WHEN d.status = 'ready' THEN d.chunk_count ELSE 0 END), 0) AS chunk_count
                FROM kb_collection c
                LEFT JOIN kb_document d ON d.kb_id = c.id
                GROUP BY c.id, c.name, c.description, c.created_at, c.updated_at
                ORDER BY c.created_at DESC
                """, (rs, rowNum) -> new KbCollectionView(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getInt("doc_count"),
                rs.getInt("chunk_count"),
                toOffsetDateTime(rs.getTimestamp("created_at")),
                toOffsetDateTime(rs.getTimestamp("updated_at"))
        ));
    }

    public KbCollectionView createCollection(String name, String description) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("知识库名称不能为空");
        }
        String id = "kb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String cleanName = name.trim();
        String cleanDesc = description == null ? "" : description.trim();
        jdbc.update("""
                INSERT INTO kb_collection (id, name, description)
                VALUES (?, ?, ?)
                """, id, cleanName, cleanDesc);
        return getCollectionOrThrow(id);
    }

    public KbCollectionView updateCollection(String kbId, String name, String description) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("知识库名称不能为空");
        }
        int updated = jdbc.update("""
                UPDATE kb_collection
                SET name = ?, description = ?, updated_at = NOW()
                WHERE id = ?
                """, name.trim(), description == null ? "" : description.trim(), kbId);
        if (updated == 0) {
            throw new IllegalArgumentException("知识库不存在：" + kbId);
        }
        return getCollectionOrThrow(kbId);
    }

    public boolean deleteCollection(String kbId) {
        int deleted = jdbc.update("DELETE FROM kb_collection WHERE id = ?", kbId);
        return deleted > 0;
    }

    public KbCollectionView getCollectionOrThrow(String kbId) {
        List<KbCollectionView> list = jdbc.query("""
                SELECT c.id, c.name, c.description, c.created_at, c.updated_at,
                       COUNT(DISTINCT d.id) AS doc_count,
                       COALESCE(SUM(CASE WHEN d.status = 'ready' THEN d.chunk_count ELSE 0 END), 0) AS chunk_count
                FROM kb_collection c
                LEFT JOIN kb_document d ON d.kb_id = c.id
                WHERE c.id = ?
                GROUP BY c.id, c.name, c.description, c.created_at, c.updated_at
                """, (rs, rowNum) -> new KbCollectionView(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getInt("doc_count"),
                rs.getInt("chunk_count"),
                toOffsetDateTime(rs.getTimestamp("created_at")),
                toOffsetDateTime(rs.getTimestamp("updated_at"))
        ), kbId);
        if (list.isEmpty()) {
            throw new IllegalArgumentException("知识库不存在：" + kbId);
        }
        return list.get(0);
    }

    // ==================== 2. 文档管理与向量化入库 ====================

    public List<KbDocumentView> listDocuments(String kbId) {
        return jdbc.query("""
                SELECT id, kb_id, title, source_type, status, error_message,
                       chunk_count, embedding_model, created_at, updated_at
                FROM kb_document
                WHERE kb_id = ?
                ORDER BY created_at DESC
                """, (rs, rowNum) -> new KbDocumentView(
                rs.getString("id"),
                rs.getString("kb_id"),
                rs.getString("title"),
                rs.getString("source_type"),
                rs.getString("status"),
                rs.getString("error_message"),
                rs.getInt("chunk_count"),
                rs.getString("embedding_model"),
                toOffsetDateTime(rs.getTimestamp("created_at")),
                toOffsetDateTime(rs.getTimestamp("updated_at"))
        ), kbId);
    }

    public List<KbChunkView> listChunks(String docId) {
        return jdbc.query("""
                SELECT id, doc_id, chunk_index, heading, content
                FROM kb_chunk
                WHERE doc_id = ?
                ORDER BY chunk_index ASC
                """, (rs, rowNum) -> new KbChunkView(
                rs.getLong("id"),
                rs.getString("doc_id"),
                rs.getInt("chunk_index"),
                rs.getString("heading"),
                rs.getString("content")
        ), docId);
    }

    public boolean deleteDocument(String docId) {
        int deleted = jdbc.update("DELETE FROM kb_document WHERE id = ?", docId);
        return deleted > 0;
    }

    /**
     * 离线建索引（使用默认切片参数 600 / 80）。
     */
    public KbDocumentView ingestText(String kbId, String title, String content, String sourceType) {
        return ingestText(kbId, title, content, sourceType, null, null);
    }

    /**
     * 仅预览切片切分效果（不调 Embedding API、不落库，供前端调节 maxChars / overlap 实时观察）。
     */
    public List<TextChunker.Chunk> previewChunks(String content, Integer maxChars, Integer overlap) {
        int safeMax = maxChars != null ? Math.max(150, Math.min(maxChars, 2000)) : TextChunker.DEFAULT_MAX_CHARS;
        int safeOverlap = overlap != null ? Math.max(0, Math.min(overlap, safeMax / 2)) : TextChunker.DEFAULT_OVERLAP;
        return chunker.split(content, safeMax, safeOverlap);
    }

    /**
     * 离线建索引：切片 → 分批调 Embedding 模型 → 事务原子落库。
     */
    public KbDocumentView ingestText(
            String kbId,
            String title,
            String content,
            String sourceType,
            Integer maxChars,
            Integer overlap
    ) {
        getCollectionOrThrow(kbId);
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("文档标题不能为空");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("文档正文不能为空");
        }

        List<TextChunker.Chunk> chunks = previewChunks(content, maxChars, overlap);
        if (chunks.isEmpty()) {
            throw new IllegalArgumentException("文档正文切片结果为空");
        }

        // 在事务外调用外部 Embedding API，避免长耗时 HTTP 占住数据库连接
        List<float[]> allVectors = new ArrayList<>(chunks.size());
        String usedModel = null;
        for (int i = 0; i < chunks.size(); i += EMBED_BATCH_SIZE) {
            int end = Math.min(i + EMBED_BATCH_SIZE, chunks.size());
            List<String> batchTexts = chunks.subList(i, end).stream()
                    .map(c -> c.heading().isBlank() ? c.content() : c.heading() + "\n" + c.content())
                    .toList();
            EmbeddingProvider.EmbeddingResult res = embeddingProvider.embedBatch(batchTexts);
            usedModel = res.modelName();
            if (res.vectors().size() != batchTexts.size()) {
                throw new IllegalStateException("Embedding 返回条数与切片数不匹配");
            }
            for (float[] vec : res.vectors()) {
                validateDimension(vec, usedModel);
                allVectors.add(vec);
            }
        }

        String docId = "doc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String cleanTitle = title.trim();
        String cleanSource = (sourceType == null || sourceType.isBlank()) ? "text" : sourceType.trim();
        String finalModel = usedModel;

        // 原子写入文档行与全部切片向量，杜绝半截脏数据
        transactionTemplate.executeWithoutResult(status -> {
            jdbc.update("""
                    INSERT INTO kb_document (id, kb_id, title, source_type, status, chunk_count, embedding_model)
                    VALUES (?, ?, ?, ?, 'ready', ?, ?)
                    """, docId, kbId, cleanTitle, cleanSource, chunks.size(), finalModel);

            for (int i = 0; i < chunks.size(); i++) {
                TextChunker.Chunk c = chunks.get(i);
                jdbc.update("""
                        INSERT INTO kb_chunk (kb_id, doc_id, chunk_index, heading, content, embedding)
                        VALUES (?, ?, ?, ?, ?, ?::vector)
                        """, kbId, docId, c.index(), c.heading(), c.content(), toPgVectorLiteral(allVectors.get(i)));
            }
            jdbc.update("UPDATE kb_collection SET updated_at = NOW() WHERE id = ?", kbId);
        });

        log.info("[RAG] 文档入库成功 kbId={} docId={} title='{}' chunks={} model={}",
                kbId, docId, cleanTitle, chunks.size(), finalModel);
        return listDocuments(kbId).stream()
                .filter(d -> d.id().equals(docId))
                .findFirst()
                .orElseThrow();
    }

    // ==================== 3. 在线语义召回（pgvector 余弦相似度） ====================

    /**
     * 按语义相似度召回 Top-K 切片。
     *
     * @param query 自然语言检索词
     * @param kbIds 可选的知识库 ID 列表；为空时检索全部知识库
     * @param topK  返回条数（限制在 1~20 之间）
     */
    public List<KnowledgeHit> search(String query, List<String> kbIds, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        int safeTopK = Math.max(1, Math.min(topK, 20));
        float[] queryVec = embeddingProvider.embed(query.trim());
        validateDimension(queryVec, "query");
        String vecLiteral = toPgVectorLiteral(queryVec);

        List<String> cleanKbIds = kbIds == null ? List.of() : kbIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .distinct()
                .toList();

        StringBuilder sql = new StringBuilder("""
                SELECT c.id, c.kb_id, col.name AS kb_name, c.doc_id, d.title AS doc_title,
                       c.heading, c.content,
                       1 - (c.embedding <=> ?::vector) AS score
                FROM kb_chunk c
                JOIN kb_document d ON d.id = c.doc_id
                JOIN kb_collection col ON col.id = c.kb_id
                WHERE d.status = 'ready'
                """);

        List<Object> params = new ArrayList<>();
        params.add(vecLiteral);

        // 过滤条件必须在 ORDER BY ... LIMIT 之前下推，避免先取 Top-K 再过滤导致结果为空
        if (!cleanKbIds.isEmpty()) {
            sql.append(" AND c.kb_id IN (");
            for (int i = 0; i < cleanKbIds.size(); i++) {
                if (i > 0) sql.append(", ");
                sql.append('?');
                params.add(cleanKbIds.get(i));
            }
            sql.append(")\n");
        }

        sql.append(" ORDER BY c.embedding <=> ?::vector ASC LIMIT ?");
        params.add(vecLiteral);
        params.add(safeTopK);

        return jdbc.query(sql.toString(), (rs, rowNum) -> new KnowledgeHit(
                rs.getLong("id"),
                rs.getString("kb_id"),
                rs.getString("kb_name"),
                rs.getString("doc_id"),
                rs.getString("doc_title"),
                rs.getString("heading"),
                rs.getString("content"),
                rs.getDouble("score")
        ), params.toArray());
    }

    private static void validateDimension(float[] vec, String modelHint) {
        if (vec == null || vec.length != EXPECTED_VECTOR_DIM) {
            int actual = vec == null ? 0 : vec.length;
            throw new IllegalStateException(
                    "Embedding 向量维度不匹配（期望 " + EXPECTED_VECTOR_DIM + "，实际 " + actual + "，模型=" + modelHint + "）。"
                            + "请确认 EMBEDDING 角色使用的是 1024 维模型（如 BAAI/bge-m3）。"
            );
        }
    }

    private static String toPgVectorLiteral(float[] vec) {
        StringBuilder sb = new StringBuilder(vec.length * 10);
        sb.append('[');
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(vec[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    private static OffsetDateTime toOffsetDateTime(Timestamp ts) {
        return ts == null ? null : ts.toInstant().atOffset(ZoneOffset.UTC);
    }
}
