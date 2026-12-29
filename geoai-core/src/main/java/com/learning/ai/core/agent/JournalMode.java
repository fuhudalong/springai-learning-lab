package com.learning.ai.core.agent;

/**
 * 运行记账模式（取代隐晦的 boolean 开关）：
 * - {@link #FULL}：主智能体使用，写完整对话事件（THINKING/TOOL_CALL/TOOL_RESULT/FINAL）+ ScenePatch；
 * - {@link #ACTIONS_ONLY}：子智能体使用，只持久化真实产生的 ScenePatch 并实时推前端，不污染主对话历史。
 */
public enum JournalMode {
    FULL,
    ACTIONS_ONLY
}
