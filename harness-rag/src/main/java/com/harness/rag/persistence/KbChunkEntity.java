package com.harness.rag.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 知识库切片 JPA 实体（映射 kb_chunk 表的基础字段）。
 *
 * <p>说明：Hibernate 默认不认识 pgvector 的 {@code vector(1024)} 列类型，
 * 为保持 {@code ddl-auto: validate} 零报错且不引入第三方方言依赖，
 * 本实体不直接映射 {@code embedding} 列，向量的写入与 {@code <=>} 余弦检索统一收口在 {@code KbChunkRepository}。</p>
 */
@Entity
@Table(name = "kb_chunk")
public class KbChunkEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "kb_id", length = 64, nullable = false)
    private String kbId;

    @Column(name = "doc_id", length = 64, nullable = false)
    private String docId;

    @Column(name = "chunk_index", nullable = false)
    private int chunkIndex;

    @Column(name = "heading", length = 255, nullable = false)
    private String heading = "";

    @Column(name = "content", nullable = false, columnDefinition = "TEXT")
    private String content;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getKbId() {
        return kbId;
    }

    public void setKbId(String kbId) {
        this.kbId = kbId;
    }

    public String getDocId() {
        return docId;
    }

    public void setDocId(String docId) {
        this.docId = docId;
    }

    public int getChunkIndex() {
        return chunkIndex;
    }

    public void setChunkIndex(int chunkIndex) {
        this.chunkIndex = chunkIndex;
    }

    public String getHeading() {
        return heading;
    }

    public void setHeading(String heading) {
        this.heading = heading;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }
}
