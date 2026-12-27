package com.learning.ai.host.llm;

/**
 * 模型连通性与延迟探测结果（对应 ba/host/llm/probes.py）。
 */
public record ModelProbeResult(
        String id,
        String modelName,
        boolean ok,
        long latencyMs,
        String message
) {
}
