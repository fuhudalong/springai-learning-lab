package com.harness.core.model.sandbox;

/**
 * 工作区目录项摘要（对标 ba/core/protocols/execution.py LsEntry）。
 */
public record LsEntry(
        String name,
        boolean directory,
        long size
) {
}
