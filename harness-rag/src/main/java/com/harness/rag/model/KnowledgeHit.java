package com.harness.rag.model;

/**
 * 语义召回命中结果（携带来源库名、文档标题、章节标题与余弦相似度分数）。
 */
public record KnowledgeHit(
        long chunkId,
        String kbId,
        String kbName,
        String docId,
        String docTitle,
        String heading,
        String content,
        double score
) {}
