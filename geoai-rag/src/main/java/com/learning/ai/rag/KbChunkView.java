package com.learning.ai.rag;

/**
 * 单条文档切片视图（供前端查看文档切分效果）。
 */
public record KbChunkView(
        long id,
        String docId,
        int chunkIndex,
        String heading,
        String content
) {}
