package com.harness.rag.service;

import java.util.ArrayList;
import java.util.List;

/**
 * 纯 Java 文本切片器（支持 Markdown 标题追踪 + 段落聚合 + Overlap 重叠）。
 *
 * <p>工程要点（吸收 blade_hub/kb 实战经验）：
 * 1. 默认单块上限 600 字（远低于 Agent 工具截断上限 4000 字），避免命中内容落在被截掉的尾巴上；
 * 2. 相邻切片保留 80 字重叠（overlap），防止关键地名、部队番号或坐标被从中间切断；
 * 3. 自动追踪最近出现的 Markdown 标题（# / ## / ###），作为切片的 heading 元数据便于溯源引用。</p>
 */
public class TextChunker {

    public static final int DEFAULT_MAX_CHARS = 600;
    public static final int DEFAULT_OVERLAP = 80;

    public record Chunk(int index, String heading, String content) {}

    public List<Chunk> split(String rawText) {
        return split(rawText, DEFAULT_MAX_CHARS, DEFAULT_OVERLAP);
    }

    public List<Chunk> split(String rawText, int maxChars, int overlap) {
        if (rawText == null || rawText.isBlank()) {
            return List.of();
        }
        int safeMax = Math.max(100, maxChars);
        int safeOverlap = Math.max(0, Math.min(overlap, safeMax / 3));

        // 统一换行符并按行扫描，既能捕捉 Markdown 标题，又能按空行识别自然段
        String normalized = rawText.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);

        List<SectionParagraph> paragraphs = new ArrayList<>();
        String currentHeading = "";
        StringBuilder paraBuf = new StringBuilder();

        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            if (isMarkdownHeading(trimmed)) {
                flushParagraph(paragraphs, currentHeading, paraBuf);
                currentHeading = stripHeadingPrefix(trimmed);
                continue;
            }
            if (trimmed.isEmpty()) {
                flushParagraph(paragraphs, currentHeading, paraBuf);
                continue;
            }
            if (!paraBuf.isEmpty()) {
                paraBuf.append('\n');
            }
            paraBuf.append(trimmed);
        }
        flushParagraph(paragraphs, currentHeading, paraBuf);

        // 将自然段聚合成不超过 safeMax 的切片；遇标题切换或超长时落盘
        List<Chunk> result = new ArrayList<>();
        StringBuilder chunkBuf = new StringBuilder();
        String chunkHeading = "";
        int chunkIndex = 0;

        for (SectionParagraph sp : paragraphs) {
            String p = sp.text();
            // 单个自然段本身超长：先清空当前缓冲，再按窗口硬切
            if (p.length() > safeMax) {
                if (!chunkBuf.isEmpty()) {
                    result.add(new Chunk(chunkIndex++, chunkHeading, chunkBuf.toString().trim()));
                    chunkBuf.setLength(0);
                }
                int start = 0;
                while (start < p.length()) {
                    int end = Math.min(start + safeMax, p.length());
                    String slice = p.substring(start, end).trim();
                    if (!slice.isEmpty()) {
                        result.add(new Chunk(chunkIndex++, sp.heading(), slice));
                    }
                    if (end >= p.length()) {
                        break;
                    }
                    start = Math.max(start + 1, end - safeOverlap);
                }
                chunkHeading = sp.heading();
                continue;
            }

            boolean headingChanged = !chunkBuf.isEmpty() && !sp.heading().equals(chunkHeading);
            boolean wouldOverflow = !chunkBuf.isEmpty() && (chunkBuf.length() + 2 + p.length() > safeMax);

            if (headingChanged || wouldOverflow) {
                String finished = chunkBuf.toString().trim();
                result.add(new Chunk(chunkIndex++, chunkHeading, finished));
                chunkBuf.setLength(0);

                // 同章节续切时带上 overlap 尾巴，跨章节时不强行把上一章尾巴混进下一章
                if (!headingChanged && safeOverlap > 0 && finished.length() > safeOverlap) {
                    chunkBuf.append(finished.substring(finished.length() - safeOverlap));
                }
            }

            if (chunkBuf.isEmpty()) {
                chunkHeading = sp.heading();
            } else {
                chunkBuf.append("\n\n");
            }
            chunkBuf.append(p);
        }

        if (!chunkBuf.isEmpty()) {
            String tail = chunkBuf.toString().trim();
            if (!tail.isEmpty()) {
                result.add(new Chunk(chunkIndex, chunkHeading, tail));
            }
        }
        return result;
    }

    private static void flushParagraph(List<SectionParagraph> out, String heading, StringBuilder buf) {
        if (!buf.isEmpty()) {
            String text = buf.toString().trim();
            if (!text.isEmpty()) {
                out.add(new SectionParagraph(heading, text));
            }
            buf.setLength(0);
        }
    }

    private static boolean isMarkdownHeading(String line) {
        return line.startsWith("# ") || line.startsWith("## ")
                || line.startsWith("### ") || line.startsWith("#### ");
    }

    private static String stripHeadingPrefix(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == '#') {
            i++;
        }
        String title = line.substring(i).trim();
        return title.length() > 200 ? title.substring(0, 200) : title;
    }

    private record SectionParagraph(String heading, String text) {}
}
