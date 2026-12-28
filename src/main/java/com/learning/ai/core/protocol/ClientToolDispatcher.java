package com.learning.ai.core.protocol;

import java.util.concurrent.CompletableFuture;

/**
 * 客户端双向工具调度口（依赖倒置 SPI，对标 ba 的 pause_tool 挂起回传机制）。
 *
 * <p>职责边界：core/ 只声明“我需要登记一个挂起请求、按 callId 清理、按 runId 批量取消”；
 * 具体的内存表、超时与 HTTP 回传校验全部放在 host/run/ClientToolBroker 实现。</p>
 */
public interface ClientToolDispatcher {

    /** 登记一次待前端回传的工具调用，返回 Future 供工具线程短时挂起等待 */
    CompletableFuture<String> register(String callId, String sessionId, String runId, String toolName);

    /** 超时、异常或完成后移除登记，防止内存泄漏 */
    void remove(String callId);

    /** 用户取消或 SSE 断开时，立即中断该 runId 下所有仍在等待前端回传的调用 */
    void cancelRun(String runId);
}
