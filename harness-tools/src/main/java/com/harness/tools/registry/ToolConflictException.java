package com.harness.tools.registry;

/**
 * 工具提供方名或工具命名空间冲突异常（Fail-Fast 拦截隐式覆盖，对标 ba ToolConflictError）。
 */
public class ToolConflictException extends IllegalStateException {

    public ToolConflictException(String message) {
        super(message);
    }
}
