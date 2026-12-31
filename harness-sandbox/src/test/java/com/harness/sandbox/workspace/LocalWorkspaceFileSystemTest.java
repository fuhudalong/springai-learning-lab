package com.harness.sandbox.workspace;

import com.harness.core.model.sandbox.EditResult;
import com.harness.core.model.sandbox.GrepMatch;
import com.harness.core.model.sandbox.LsEntry;
import com.harness.core.model.sandbox.ReadResult;
import com.harness.core.model.sandbox.WriteResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证绑定挂载工作区文件系统的 Read / Write / Edit / ListDir / Grep 与伪二进制拦截。
 */
class LocalWorkspaceFileSystemTest {

    @TempDir
    Path tempDir;

    @Test
    void writeReadEditListAndGrepWorkWithinSession() {
        LocalWorkspaceFileSystem fs = new LocalWorkspaceFileSystem(new WorkspacePathGuard(tempDir));

        WriteResult w = fs.writeFile("sess-1", "src/hello.py", "line1\nprint('old')\nline3\n");
        assertEquals("src/hello.py", w.displayPath());
        assertTrue(w.bytesWritten() > 0);

        ReadResult r = fs.readFile("sess-1", "/workspace/src/hello.py", 0, 2);
        assertEquals(3, r.totalLines());
        assertTrue(r.truncated());
        assertTrue(r.content().contains("1\tline1"));
        assertTrue(r.content().contains("2\tprint('old')"));

        EditResult e = fs.editFile("sess-1", "src/hello.py", "print('old')", "print('new')");
        assertEquals(1, e.replacements());
        ReadResult afterEdit = fs.readFile("sess-1", "src/hello.py", 0, 10);
        assertTrue(afterEdit.content().contains("print('new')"));
        assertFalse(afterEdit.truncated());

        List<LsEntry> rootEntries = fs.listDirectory("sess-1", ".");
        assertEquals(1, rootEntries.size());
        assertEquals("src", rootEntries.get(0).name());
        assertTrue(rootEntries.get(0).directory());

        List<GrepMatch> matches = fs.grep("sess-1", "print\\('new'\\)", ".", "*.py", 10);
        assertEquals(1, matches.size());
        assertEquals("src/hello.py", matches.get(0).displayPath());
        assertEquals(2, matches.get(0).lineNumber());
    }

    @Test
    void rejectsAmbiguousEditAndFakeBinaryWrite() {
        LocalWorkspaceFileSystem fs = new LocalWorkspaceFileSystem(new WorkspacePathGuard(tempDir));
        fs.writeFile("sess-1", "dup.txt", "foo\nfoo\n");

        assertThrows(IllegalArgumentException.class, () -> fs.editFile("sess-1", "dup.txt", "foo", "bar"));
        assertThrows(IllegalArgumentException.class, () -> fs.writeFile("sess-1", "report.docx", "plain text"));
        assertThrows(IllegalArgumentException.class, () -> fs.writeFile("sess-1", "sheet.xlsx", "a,b,c"));
    }
}
