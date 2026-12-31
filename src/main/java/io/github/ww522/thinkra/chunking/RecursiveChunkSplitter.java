package io.github.ww522.thinkra.chunking;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 递归分隔→相邻小块合并→有限重叠；所有片段始终是原文的连续子串。 */
public final class RecursiveChunkSplitter {
    private static final List<Pattern> SEPARATORS =
            List.of(
                    Pattern.compile("\\r?\\n[ \\t]*\\r?\\n"),
                    Pattern.compile("\\r?\\n"),
                    Pattern.compile("[。！？.!?；;]"),
                    Pattern.compile("[，,、]"),
                    Pattern.compile("[ \\t]+"));
    private static final Pattern FENCE = Pattern.compile(" {0,3}(`{3,}|~{3,})(.*)");
    private final Encoding encoding =
            Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
    private final ChunkingSettings settings;

    public record Span(int start, int end, boolean splitCodeBlock) {}

    public RecursiveChunkSplitter(ChunkingSettings settings) {
        this.settings = settings;
    }

    public int tokens(String text) {
        return encoding.countTokens(text);
    }

    public boolean fits(String text) {
        return text.codePointCount(0, text.length()) <= settings.maxChars()
                && tokens(text) <= settings.maxTokens();
    }

    public List<Span> split(String text, int start, int end, boolean markdown) {
        List<Span> units = new ArrayList<>();
        if (markdown) {
            splitAroundFences(text, start, end, units);
        } else {
            divide(text, start, end, 0, false, units);
        }
        List<Span> chunks = new ArrayList<>();
        int currentStart = -1;
        int currentEnd = -1;
        boolean splitCode = false;
        for (Span unit : units) {
            if (currentStart >= 0 && !fits(text.substring(currentStart, unit.end()))) {
                add(chunks, new Span(currentStart, currentEnd, splitCode));
                int overlapStart = overlapStart(text, currentStart, currentEnd);
                // 不从代码块内部取重叠；不为重叠挤掉本轮新内容。
                if (!unit.splitCodeBlock()
                        && !splitCode
                        && overlapStart < currentEnd
                        && fits(text.substring(overlapStart, unit.end()))
                        && !containsFence(text.substring(currentStart, currentEnd))) {
                    currentStart = overlapStart;
                } else {
                    currentStart = unit.start();
                }
                splitCode = false;
            }
            if (currentStart < 0) {
                currentStart = unit.start();
            }
            currentEnd = unit.end();
            splitCode |= unit.splitCodeBlock();
        }
        if (currentStart >= 0) {
            add(chunks, new Span(currentStart, currentEnd, splitCode));
        }
        return chunks;
    }

    private int overlapStart(String text, int start, int end) {
        int count = Math.min(settings.overlapChars(), text.codePointCount(start, end));
        int candidate = text.offsetByCodePoints(end, -count);
        // 优先从最近的句子/行边界开始；没有边界时保留精确的码点后缀。
        for (int offset = candidate; offset < end; offset++) {
            if ("\n。！？；.!?;".indexOf(text.charAt(offset)) >= 0 && offset + 1 < end) {
                return offset + 1;
            }
        }
        return candidate;
    }

    private boolean containsFence(String text) {
        return text.contains("```") || text.contains("~~~");
    }

    private void add(List<Span> result, Span span) {
        if (result.size() >= settings.maxChunks()) {
            throw new IllegalArgumentException("正文切分片段过多，请拆分为多个较小文档。");
        }
        result.add(span);
    }

    private void splitAroundFences(String text, int start, int end, List<Span> units) {
        int normalStart = start;
        int fenceStart = -1;
        String marker = null;
        int position = start;
        while (position < end) {
            int newline = text.indexOf('\n', position);
            int lineEnd = newline < 0 || newline >= end ? end : newline + 1;
            String line = text.substring(position, lineEnd).stripTrailing();
            Matcher fence = FENCE.matcher(line);
            if (fence.matches()) {
                String run = fence.group(1);
                if (marker == null && !(run.charAt(0) == '`' && fence.group(2).contains("`"))) {
                    divide(text, normalStart, position, 0, false, units);
                    marker = run;
                    fenceStart = position;
                } else if (marker != null
                        && run.charAt(0) == marker.charAt(0)
                        && run.length() >= marker.length()
                        && fence.group(2).isBlank()) {
                    divide(
                            text,
                            fenceStart,
                            lineEnd,
                            0,
                            !fits(text.substring(fenceStart, lineEnd)),
                            units);
                    marker = null;
                    normalStart = lineEnd;
                }
            }
            position = lineEnd;
        }
        if (marker != null) {
            divide(text, fenceStart, end, 0, !fits(text.substring(fenceStart, end)), units);
        } else {
            divide(text, normalStart, end, 0, false, units);
        }
    }

    private void divide(
            String text, int start, int end, int level, boolean splitCode, List<Span> result) {
        if (start >= end) {
            return;
        }
        String part = text.substring(start, end);
        if (part.isBlank()) {
            return;
        }
        if (fits(part)) {
            result.add(new Span(start, end, splitCode));
            return;
        }
        if (level >= SEPARATORS.size()) {
            splitCodePoints(text, start, end, splitCode, result);
            return;
        }
        Matcher matcher = SEPARATORS.get(level).matcher(text);
        matcher.region(start, end);
        int cursor = start;
        while (matcher.find()) {
            int boundary = matcher.end();
            divide(text, cursor, boundary, level + 1, splitCode, result);
            cursor = boundary;
        }
        divide(text, cursor, end, level + 1, splitCode, result);
    }

    private void splitCodePoints(
            String text, int start, int end, boolean splitCode, List<Span> result) {
        int cursor = start;
        int remainingChars = text.codePointCount(start, end);
        while (cursor < end) {
            int available = Math.min(settings.maxChars(), remainingChars);
            int low = 1;
            int high = available;
            int best = cursor;
            int bestChars = 0;
            while (low <= high) {
                int middle = (low + high) >>> 1;
                int boundary = text.offsetByCodePoints(cursor, middle);
                if (tokens(text.substring(cursor, boundary)) <= settings.maxTokens()) {
                    best = boundary;
                    bestChars = middle;
                    low = middle + 1;
                } else {
                    high = middle - 1;
                }
            }
            if (best == cursor) {
                throw new IllegalArgumentException("单个字符超过token预算。");
            }
            result.add(new Span(cursor, best, splitCode));
            int overlap = 0;
            if (best < end && !splitCode) {
                overlap = Math.min(settings.overlapChars(), bestChars / 2);
                cursor = text.offsetByCodePoints(best, -overlap);
            } else {
                cursor = best;
            }
            remainingChars -= bestChars - overlap;
            if (result.size() > settings.maxChunks() * settings.maxChars()) {
                throw new IllegalArgumentException("正文过长，请拆分为多个较小文档。");
            }
        }
    }
}
