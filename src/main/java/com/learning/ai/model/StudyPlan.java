package com.learning.ai.model;

import java.util.List;

/**
 * 结构化输出（Structured Output）示例对象。
 * Spring AI 会自动生成 JSON Schema 注入 Prompt，并把大模型返回的 JSON 反序列化成这个 Java Record。
 */
public record StudyPlan(
        String topic,
        String level,
        List<Stage> stages
) {
    public record Stage(
            int week,
            String goal,
            List<String> tasks
    ) {
    }
}
