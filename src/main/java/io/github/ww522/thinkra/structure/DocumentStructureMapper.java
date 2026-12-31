package io.github.ww522.thinkra.structure;

import io.github.ww522.thinkra.chunking.ChunkingSettings;
import io.github.ww522.thinkra.chunking.RecursiveChunkSplitter;
import io.github.ww522.thinkra.chunking.StructuredDocumentChunker;
import io.github.ww522.thinkra.docx.DocxStructureParser;
import io.github.ww522.thinkra.pdf.PdfPageTextParser;
import io.github.ww522.thinkra.structure.StructureIdentity.EmbeddingProfile;
import io.github.ww522.thinkra.structure.StructureIdentity.Scope;
import io.github.ww522.thinkra.structure.StructureIdentity.Version;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;

/** E03有界结构映射；不注册Bean，不读取数据库、不调用Embedding，也不替换legacy切分入口。 */
public final class DocumentStructureMapper {
    public record Settings(ChunkingSettings parents, ChunkingSettings children, int maxSourceUtf16Chars) {
        public Settings {
            if (parents.overlapChars() != 0 || maxSourceUtf16Chars < 1) {
                throw new IllegalArgumentException("父段不重叠，正文上限必须为正数。");
            }
        }
        public static Settings defaults() {
            return new Settings(new ChunkingSettings(2400, 0, 1200, 200), ChunkingSettings.defaults(), 100_000);
        }
    }

    public record Locator(String kind, Integer physicalPageNumber, Integer bodyIndex,
                          Integer tableIndex, Integer row, Integer column) {}
    public record LocatedSpan(int startOffset, int endOffset, Locator locator) {}
    public record Parent(String parentId, int ordinal, int startOffset, int endOffset, String sourceText,
                         List<String> headingPath, List<LocatedSpan> locations, int estimatedTokens,
                         boolean splitStructuralUnit) {
        public Parent { headingPath = List.copyOf(headingPath); locations = List.copyOf(locations); }
    }
    public record Child(String chunkId, String parentId, int ordinal, int startOffset, int endOffset,
                        String sourceText, String sourceTextHash, List<LocatedSpan> locations,
                        int estimatedTokens, boolean splitCodeBlock) {
        public Child { locations = List.copyOf(locations); }
    }
    public record ChildReference(Scope scope, String sourceVersionId, String indexGenerationId,
                                 String childId, String parentId) {}
    public record Mapping(Version identity, String extractionKind, String sourceText,
                          List<Parent> parents, List<Child> children, List<String> warnings) {
        public Mapping { parents = List.copyOf(parents); children = List.copyOf(children); warnings = List.copyOf(warnings); }

        /** 只解析完整作用域内的真实子块关联；这是关联一致性，不代替数据库授权。 */
        public Optional<Parent> parentFor(ChildReference reference) {
            if (!identity.scope().equals(reference.scope())
                    || !identity.sourceVersionId().equals(reference.sourceVersionId())
                    || !identity.indexGenerationId().equals(reference.indexGenerationId())) return Optional.empty();
            boolean linked = children.stream().anyMatch(c -> c.chunkId().equals(reference.childId())
                    && c.parentId().equals(reference.parentId()));
            return linked ? parents.stream().filter(p -> p.parentId().equals(reference.parentId())).findFirst() : Optional.empty();
        }
    }

    private record Unit(int start, int end) {}
    private record Region(int start, int end, int bodyStart, List<String> headings, List<Unit> units) {}
    private record ParentRange(int start, int end, boolean structuralSplit, boolean codeSplit) {}
    private record Input(String format, String byteHash, String textHash, String parserVersion,
                         String normalizationVersion, String extractionKind, String text, boolean markdown,
                         List<LocatedSpan> locations, List<Region> regions, List<String> warnings) {}

    private final Settings settings;
    private final RecursiveChunkSplitter parentSplitter;
    private final RecursiveChunkSplitter childSplitter;

    public DocumentStructureMapper() { this(Settings.defaults()); }
    public DocumentStructureMapper(Settings settings) {
        this.settings = settings;
        parentSplitter = new RecursiveChunkSplitter(settings.parents());
        childSplitter = new RecursiveChunkSplitter(settings.children());
    }

    /** 仅处理有真实原始字节的新输入；不从legacy raw_hash伪造文件hash或回填旧ID。 */
    public Mapping mapText(Scope scope, byte[] bytes, boolean markdown, EmbeddingProfile embedding) {
        if (bytes == null || bytes.length == 0 || bytes.length > 5 * 1024 * 1024) {
            throw new IllegalArgumentException("文本输入须为非空且不超过5MiB的原始字节。");
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException invalid) { throw new IllegalArgumentException("文本必须为有效UTF-8。", invalid); }
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        if (text.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t')) {
            throw new IllegalArgumentException("文本不能包含二进制控制字符。");
        }
        List<Region> regions = new ArrayList<>();
        if (markdown) {
            for (var section : new StructuredDocumentChunker().sections(text)) {
                regions.add(new Region(section.start(), section.end(), section.bodyStart(), section.headingComponents(), null));
            }
        } else regions.add(new Region(0, text.length(), 0, List.of(), null));
        return map(scope, new Input(markdown ? "text/markdown" : "text/plain", StructureIdentity.hash(bytes),
                hashText(text), "strict-utf8-v1", "text-lf-stripbom-v1", "UTF8_TEXT", text, markdown,
                List.of(new LocatedSpan(0, text.length(), new Locator(markdown ? "MARKDOWN" : "TEXT", null, null, null, null, null))),
                regions, List.of()), embedding);
    }

    public Mapping mapPdf(Scope scope, PdfPageTextParser.ParsedPdf parsed, EmbeddingProfile embedding) {
        List<LocatedSpan> locations = new ArrayList<>();
        List<Region> regions = new ArrayList<>();
        for (int index = 0; index < parsed.pages().size(); index++) {
            var page = parsed.pages().get(index);
            if (page.physicalPageNumber() != index + 1 || !List.of("TEXT", "EMPTY").contains(page.status())
                    || page.status().equals("EMPTY") != (page.startOffset() == page.endOffset())) {
                throw new IllegalArgumentException("PDF页码或空页范围不一致。");
            }
            locations.add(new LocatedSpan(page.startOffset(), page.endOffset(), new Locator("PDF_PAGE", page.physicalPageNumber(), null, null, null, null)));
            regions.add(new Region(page.startOffset(), page.endOffset(), page.startOffset(), List.of(), null));
        }
        List<String> warnings = new ArrayList<>(parsed.warnings());
        warnings.add("PDF_PAGES_ARE_NOT_SEMANTIC_CHAPTERS");
        return map(scope, new Input("application/pdf", parsed.byteHash(), parsed.textHash(), parsed.parserVersion(),
                parsed.normalizationVersion(), parsed.extractionKind(), parsed.sourceText(), false, locations, regions, warnings), embedding);
    }

    public Mapping mapDocx(Scope scope, DocxStructureParser.ParsedDocx parsed, EmbeddingProfile embedding) {
        List<LocatedSpan> locations = new ArrayList<>();
        List<Region> regions = new ArrayList<>();
        List<Unit> units = new ArrayList<>();
        int start = 0, bodyStart = 0;
        List<String> headings = List.of();
        for (int index = 0; index < parsed.blocks().size(); index++) {
            var block = parsed.blocks().get(index);
            var locator = block.locator();
            if (!List.of("PARAGRAPH", "HEADING", "LIST_ITEM", "TABLE_CELL").contains(block.kind()) || locator.bodyIndex() < 0) {
                throw new IllegalArgumentException("DOCX块类型或正文位置无效。");
            }
            if (block.kind().equals("TABLE_CELL") && (locator.tableIndex() == null || locator.tableIndex() < 1
                    || locator.row() == null || locator.row() < 1 || locator.column() == null || locator.column() < 1)) {
                throw new IllegalArgumentException("DOCX单元格缺少可靠行列位置。");
            }
            locations.add(new LocatedSpan(block.startOffset(), block.endOffset(), new Locator(block.kind(), null,
                    locator.bodyIndex(), locator.tableIndex(), locator.row(), locator.column())));
        }
        for (int index = 0; index < parsed.blocks().size(); index++) {
            var block = parsed.blocks().get(index);
            if (block.kind().equals("HEADING")) {
                regions.add(new Region(start, block.startOffset(), bodyStart, headings, List.copyOf(units)));
                start = block.startOffset(); bodyStart = block.endOffset(); headings = block.headingPath(); units = new ArrayList<>();
            }
            int end = block.endOffset();
            if (block.kind().equals("TABLE_CELL")) {
                while (index + 1 < parsed.blocks().size()) {
                    var next = parsed.blocks().get(index + 1);
                    if (!next.kind().equals("TABLE_CELL")
                            || next.locator().bodyIndex() != block.locator().bodyIndex()
                            || !next.locator().tableIndex().equals(block.locator().tableIndex())
                            || !next.locator().row().equals(block.locator().row())) break;
                    end = next.endOffset(); index++;
                }
            }
            units.add(new Unit(block.startOffset(), end));
        }
        regions.add(new Region(start, parsed.sourceText().length(), bodyStart, headings, List.copyOf(units)));
        return map(scope, new Input("application/vnd.openxmlformats-officedocument.wordprocessingml.document", parsed.byteHash(),
                parsed.textHash(), parsed.parserVersion(), parsed.normalizationVersion(), parsed.extractionKind(), parsed.sourceText(),
                false, locations, regions, parsed.warnings()), embedding);
    }

    private Mapping map(Scope scope, Input input, EmbeddingProfile embedding) {
        String text = input.text();
        if (text.isBlank() || text.length() > settings.maxSourceUtf16Chars() || !hashText(text).equals(input.textHash())) {
            throw new IllegalArgumentException("正文为空、超过上限或正文hash不匹配。");
        }
        int coveredEnd = 0;
        for (LocatedSpan span : input.locations()) {
            range(text, span.startOffset(), span.endOffset());
            if (span.startOffset() < coveredEnd || !text.substring(coveredEnd, span.startOffset()).isBlank()) {
                throw new IllegalArgumentException("来源范围重叠或遗漏非空白正文。");
            }
            coveredEnd = span.endOffset();
        }
        if (!text.substring(coveredEnd).isBlank()) throw new IllegalArgumentException("来源范围没有覆盖正文。");
        String sectionPolicy = policy("bounded-sections-v1", settings.parents());
        Version identity = StructureIdentity.version(scope, input.format(), input.byteHash(), input.textHash(), input.parserVersion(),
                input.normalizationVersion(), sectionPolicy, policy("recursive-child-v1", settings.children()), "none-v1", embedding);
        List<Parent> parents = new ArrayList<>();
        List<Child> children = new ArrayList<>();
        var warnings = new LinkedHashSet<>(input.warnings());
        for (Region region : input.regions()) {
            range(text, region.start(), region.end());
            if (text.substring(region.bodyStart(), region.end()).isBlank()) continue;
            for (ParentRange candidate : parentRanges(text, region, input.markdown())) {
                int from = candidate.start(), to = candidate.end();
                while (from < to && Character.isWhitespace(text.codePointAt(from))) from += Character.charCount(text.codePointAt(from));
                while (to > from && Character.isWhitespace(text.codePointBefore(to))) to -= Character.charCount(text.codePointBefore(to));
                if (to <= region.bodyStart() || text.substring(Math.max(from, region.bodyStart()), to).isBlank()) continue;
                if (parents.size() >= settings.parents().maxChunks()) throw new IllegalArgumentException("父段总数超过文档上限。");
                String parentId = StructureIdentity.id("section", identity.sourceVersionId(), sectionPolicy, parents.size(), from, to);
                String parentText = text.substring(from, to);
                parents.add(new Parent(parentId, parents.size(), from, to, parentText, region.headings(), clip(input.locations(), from, to),
                        parentSplitter.tokens(parentText), candidate.structuralSplit()));
                if (candidate.structuralSplit()) warnings.add("OVERSIZE_DOCX_UNIT_SPLIT");
                int ordinal = 0;
                for (var span : childSplitter.split(text, from, to, input.markdown() && !candidate.codeSplit())) {
                    int childStart = span.start(), childEnd = span.end();
                    while (childStart < childEnd && Character.isWhitespace(text.codePointAt(childStart))) childStart += Character.charCount(text.codePointAt(childStart));
                    while (childEnd > childStart && Character.isWhitespace(text.codePointBefore(childEnd))) childEnd -= Character.charCount(text.codePointBefore(childEnd));
                    if (childStart == childEnd) continue;
                    if (children.size() >= settings.children().maxChunks()) throw new IllegalArgumentException("子片段总数超过文档上限。");
                    String content = text.substring(childStart, childEnd);
                    String childId = StructureIdentity.id("child", identity.indexGenerationId(), parentId, ordinal, childStart, childEnd);
                    boolean codeSplit = candidate.codeSplit() || span.splitCodeBlock();
                    children.add(new Child(childId, parentId, ordinal++, childStart, childEnd, content, hashText(content),
                            clip(input.locations(), childStart, childEnd), childSplitter.tokens(content), codeSplit));
                    if (codeSplit) warnings.add("CODE_BLOCK_SPLIT_BY_BUDGET");
                }
            }
        }
        if (parents.isEmpty()) throw new IllegalArgumentException("没有包含正文的可检索父段，纯导航标题不生成映射。");
        return new Mapping(identity, input.extractionKind(), text, parents, children, List.copyOf(warnings));
    }

    private List<ParentRange> parentRanges(String text, Region region, boolean markdown) {
        if (region.units() == null) return parentSplitter.split(text, region.start(), region.end(), markdown).stream()
                .map(s -> new ParentRange(s.start(), s.end(), false, s.splitCodeBlock())).toList();
        List<ParentRange> ranges = new ArrayList<>();
        int start = -1, end = -1;
        for (Unit unit : region.units()) {
            if (text.substring(unit.start(), unit.end()).isBlank()) continue;
            if (start >= 0 && !parentSplitter.fits(text.substring(start, unit.end()))) {
                ranges.add(new ParentRange(start, end, false, false)); start = -1;
            }
            if (parentSplitter.fits(text.substring(unit.start(), unit.end()))) {
                if (start < 0) start = unit.start();
                end = unit.end();
            } else {
                for (var span : parentSplitter.split(text, unit.start(), unit.end(), false)) {
                    ranges.add(new ParentRange(span.start(), span.end(), true, false));
                }
            }
        }
        if (start >= 0) ranges.add(new ParentRange(start, end, false, false));
        return ranges;
    }

    private static List<LocatedSpan> clip(List<LocatedSpan> locations, int start, int end) {
        return locations.stream().filter(s -> s.endOffset() > start && s.startOffset() < end)
                .map(s -> new LocatedSpan(Math.max(start, s.startOffset()), Math.min(end, s.endOffset()), s.locator())).toList();
    }
    private static void range(String text, int start, int end) {
        if (start < 0 || end < start || end > text.length()
                || start < text.length() && Character.isLowSurrogate(text.charAt(start))
                || end < text.length() && Character.isLowSurrogate(text.charAt(end))) {
            throw new IllegalArgumentException("来源范围越界或切断UTF-16代理对。");
        }
    }
    private static String policy(String prefix, ChunkingSettings settings) {
        return prefix + "-c" + settings.maxChars() + "-o" + settings.overlapChars() + "-t" + settings.maxTokens() + "-n" + settings.maxChunks();
    }
    private static String hashText(String text) { return StructureIdentity.hash(text.getBytes(StandardCharsets.UTF_8)); }
}
