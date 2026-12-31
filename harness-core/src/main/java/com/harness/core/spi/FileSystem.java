package com.harness.core.spi;

import com.harness.core.model.sandbox.EditResult;
import com.harness.core.model.sandbox.GrepMatch;
import com.harness.core.model.sandbox.LsEntry;
import com.harness.core.model.sandbox.ReadResult;
import com.harness.core.model.sandbox.WriteResult;

import java.util.List;

/**
 * 会话隔离工作区文件系统 SPI（对标 ba/core/protocols/execution.py FileSystem）。
 *
 * <p>所有路径均被严格限定在指定会话的工作区根目录内，严禁目录穿越与符号链接逃逸。</p>
 */
public interface FileSystem {

    ReadResult readFile(String sessionId, String path, int offset, int limit);

    WriteResult writeFile(String sessionId, String path, String content);

    WriteResult writeBytes(String sessionId, String path, byte[] bytes);

    EditResult editFile(String sessionId, String path, String oldText, String newText);

    List<LsEntry> listDirectory(String sessionId, String path);

    List<GrepMatch> grep(String sessionId, String pattern, String path, String includeGlob, int maxMatches);
}
