package io.github.ww522.thinkra.chunking;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 结构层保留标题归属；递归层控制长度。正文不补写标题，偏移可直接定位原文。 */
public final class StructuredDocumentChunker {
    private static final Pattern HEADING = Pattern.compile(" {0,3}(#{1,6})[ \\t]+(.+?)\\s*$");
    private static final Pattern FENCE = Pattern.compile(" {0,3}(`{3,}|~{3,})(.*)");
    private static final Pattern SETEXT = Pattern.compile(" {0,3}(=+|-+)[ \\t]*");

    /** 共享结构边界；legacy切分仍使用start/end，E03可用bodyStart识别纯导航标题。 */
    public record Section(int start, int end, String headingPath, int bodyStart, List<String> headingComponents) {
        public Section { headingComponents = List.copyOf(headingComponents); }
    }

    public List<Section> sections(String text) {
        List<Section> sections = new ArrayList<>();
        String[] headings = new String[6];
        int sectionStart = 0;
        int bodyStart = 0;
        String path = "";
        List<String> pathComponents = List.of();
        String fenceMarker = null;
        int position = 0;
        while (position < text.length()) {
            int lineEnd = lineEnd(text, position);
            String line = text.substring(position, lineEnd).stripTrailing();
            Matcher fence = FENCE.matcher(line);
            if (fence.matches()) {
                String run = fence.group(1);
                if (fenceMarker == null
                        && !(run.charAt(0) == '`' && fence.group(2).contains("`"))) {
                    fenceMarker = run;
                } else if (fenceMarker != null
                        && run.charAt(0) == fenceMarker.charAt(0)
                        && run.length() >= fenceMarker.length()
                        && fence.group(2).isBlank()) {
                    fenceMarker = null;
                }
                position = lineEnd;
                continue;
            }
            Matcher heading = HEADING.matcher(line);
            int level = 0;
            String title = "";
            int headingEnd = lineEnd;
            if (fenceMarker == null && heading.matches()) {
                level = heading.group(1).length();
                title = heading.group(2).replaceFirst("[ \\t]+#+[ \\t]*$", "").strip();
            } else if (fenceMarker == null
                    && !line.isBlank()
                    && lineEnd < text.length()
                    && !line.startsWith(">")
                    && !line.matches("\\s*([-*+] |\\d+[.)] ).*")) {
                int nextEnd = lineEnd(text, lineEnd);
                Matcher underline =
                        SETEXT.matcher(text.substring(lineEnd, nextEnd).stripTrailing());
                if (underline.matches()) {
                    level = underline.group(1).charAt(0) == '=' ? 1 : 2;
                    title = line.strip();
                    headingEnd = nextEnd;
                }
            }
            if (level > 0) {
                if (position > sectionStart) {
                    sections.add(new Section(sectionStart, position, path, bodyStart, pathComponents));
                }
                headings[level - 1] = title;
                for (int index = level; index < headings.length; index++) {
                    headings[index] = null;
                }
                List<String> ancestors = new ArrayList<>();
                for (String name : headings) {
                    if (name != null) {
                        ancestors.add(name);
                    }
                }
                path = String.join(" > ", ancestors);
                pathComponents = List.copyOf(ancestors);
                sectionStart = position;
                bodyStart = headingEnd;
            }
            position = headingEnd;
        }
        sections.add(new Section(sectionStart, text.length(), path, bodyStart, pathComponents));
        return List.copyOf(sections);
    }

    private int lineEnd(String text, int start) {
        int newline = text.indexOf('\n', start);
        return newline < 0 ? text.length() : newline + 1;
    }
}
