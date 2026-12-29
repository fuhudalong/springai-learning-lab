package com.learning.ai.core.agent;

/**
 * 运行记账模式（取代隐晦的 boolean 开关）：
 * - {@link #FULL}：主智能体使用，写完整对话事件（THINKING/TOOL_CALL/TOOL_RESULT/FINAL）并向前端发送终态事件；
 * - {@link #TRACE_ONLY}：子智能体或隔离任务使用，仅通过事件流透出执行轨迹，不污染主会话历史记录。
 */
public enum JournalMode {
    FULL,
    TRACE_ONLY
}
