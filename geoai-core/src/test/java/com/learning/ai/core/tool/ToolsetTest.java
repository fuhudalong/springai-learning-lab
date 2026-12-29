package com.learning.ai.core.tool;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 通用 Toolset 治理门禁测试（重名 Fail-Fast、subset 与 excluding 裁剪）。
 */
class ToolsetTest {

    static class AlphaTools {
        @Tool(description = "示例工具 A")
        public String toolA() {
            return "a";
        }

        @Tool(description = "示例工具 B")
        public String toolB() {
            return "b";
        }
    }

    static class DuplicateTools {
        @Tool(description = "与 toolA 重名")
        public String toolA() {
            return "dup";
        }
    }

    @Test
    void supportsSubsetAndExcludingAndFailsFastOnDuplicateNames() {
        Toolset toolset = Toolset.from(List.of(new AlphaTools(), new PlanTools(null)));
        assertEquals(3, toolset.size());

        ToolCallback[] sub = toolset.subset(Set.of("toolA", "updatePlan"));
        assertEquals(2, sub.length);

        ToolCallback[] excluded = toolset.excluding(Set.of("toolB"));
        assertEquals(2, excluded.length);

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> Toolset.from(List.of(new AlphaTools(), new DuplicateTools()))
        );
        assertTrue(ex.getMessage().contains("toolA"));
    }
}
