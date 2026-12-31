package com.harness.core.spi;

import com.harness.core.model.sandbox.ExecuteResult;

import java.time.Duration;
import java.util.Map;

/**
 * 会话隔离命令执行能力 SPI（对标 ba/core/protocols/execution.py CommandRunner）。
 *
 * <p>显式以 {@code sessionId} 为第一参数，天然并发安全，无需 Python {@code ContextVar} 或 {@code ThreadLocal}。</p>
 */
public interface CommandRunner {

    ExecuteResult runCommand(
            String sessionId,
            String command,
            String cwd,
            Duration timeout,
            Map<String, String> env
    );
}
