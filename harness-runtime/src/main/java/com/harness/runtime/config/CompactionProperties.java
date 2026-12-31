package com.harness.runtime.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 上下文投影与自动压缩配置项（前缀 {@code harness.compaction}）。
 */
@Component
@ConfigurationProperties(prefix = "harness.compaction")
public class CompactionProperties {

    /** 是否在对话前自动检查水位并触发摘要压缩 */
    private boolean enabled = true;

    /** 触发自动压缩的估算 Token 高水位（默认 4500，早于 6000 硬裁剪上限，确保旧轮次先压缩而不是直接丢弃） */
    private int triggerTokens = 4_500;

    /** 投影阶段允许的历史 Token 硬预算上限 */
    private int maxHistoryTokens = 6_000;

    /** 自动压缩时原样保留的最近完整对话轮数 */
    private int keepRecentTurns = 4;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getTriggerTokens() {
        return triggerTokens;
    }

    public void setTriggerTokens(int triggerTokens) {
        this.triggerTokens = triggerTokens;
    }

    public int getMaxHistoryTokens() {
        return maxHistoryTokens;
    }

    public void setMaxHistoryTokens(int maxHistoryTokens) {
        this.maxHistoryTokens = maxHistoryTokens;
    }

    public int getKeepRecentTurns() {
        return keepRecentTurns;
    }

    public void setKeepRecentTurns(int keepRecentTurns) {
        this.keepRecentTurns = keepRecentTurns;
    }
}
