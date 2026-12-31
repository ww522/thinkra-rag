package io.github.ww522.thinkra.structure;

import java.io.ByteArrayOutputStream;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import io.github.ww522.thinkra.chunking.ChunkingSettings;
import io.github.ww522.thinkra.docx.DocxStructureParser;
import io.github.ww522.thinkra.pdf.PdfPageTextParser;
import io.github.ww522.thinkra.structure.DocumentStructureMapper.*;
import io.github.ww522.thinkra.structure.StructureIdentity.*;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class DocumentStructureMapperTest {
    private static final Scope SCOPE = new Scope(UUID.fromString("00000000-0000-0000-0000-000000000001"), "手册🚀");
    private static final EmbeddingProfile MODEL = new EmbeddingProfile("offline", "fixture", "v1", 1024, "cosine");
    private final DocumentStructureMapper mapper = new DocumentStructureMapper();

    private Mapping text(String text, boolean markdown) {
        return mapper.mapText(SCOPE, text.getBytes(StandardCharsets.UTF_8), markdown, MODEL);
    }
    private static DocumentStructureMapper small(int parents, int children) {
        return new DocumentStructureMapper(new Settings(new ChunkingSettings(80, 0, 100, parents),
                new ChunkingSettings(32, 4, 40, children), 100_000));
    }
    private static ChildReference ref(Mapping m, Scope scope, String version, String generation, String child, String parent) {
        return new ChildReference(scope, version, generation, child, parent);
    }

    @Test void identityMatchesE02GoldenAndUnicodeFrame() throws Exception {
        assertThat(StructureIdentity.id("section", "资料-v1", "sections-v1", 0, 0, 120))
                .isEqualTo("92a50ec0-ace7-30e8-9e27-66b34f09303c");
        byte[] frame = "[\"e02-id-v1\",\"section\",\"🚀\",0]".getBytes(StandardCharsets.UTF_8);
        assertThat(StructureIdentity.id("section", "🚀", 0)).isEqualTo(UUID.nameUUIDFromBytes(frame).toString());
        assertThatThrownBy(() -> StructureIdentity.id("section", 1L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void deterministicImmutableAndScoped() {
        var m = text("# 操作\n先检查电源，再启动。", true);
        assertThat(text("# 操作\n先检查电源，再启动。", true)).isEqualTo(m);
        assertThatThrownBy(() -> m.parents().clear()).isInstanceOf(UnsupportedOperationException.class);
        var child = m.children().get(0);
        var v = m.identity();
        assertThat(m.parentFor(ref(m, SCOPE, v.sourceVersionId(), v.indexGenerationId(), child.chunkId(), child.parentId())))
                .contains(m.parents().get(0));
        for (var scope : List.of(new Scope(UUID.randomUUID(), SCOPE.sourceId()), new Scope(SCOPE.knowledgeBaseId(), "other"))) {
            assertThat(m.parentFor(ref(m, scope, v.sourceVersionId(), v.indexGenerationId(), child.chunkId(), child.parentId()))).isEmpty();
        }
        assertThat(m.parentFor(ref(m, SCOPE, "old", v.indexGenerationId(), child.chunkId(), child.parentId()))).isEmpty();
        assertThat(m.parentFor(ref(m, SCOPE, v.sourceVersionId(), "old", child.chunkId(), child.parentId()))).isEmpty();
        assertThat(m.parentFor(ref(m, SCOPE, v.sourceVersionId(), v.indexGenerationId(), "missing", child.parentId()))).isEmpty();
        assertThat(m.parentFor(ref(m, SCOPE, v.sourceVersionId(), v.indexGenerationId(), child.chunkId(), "wrong"))).isEmpty();
    }

    @Test void childPolicyAndModelDoNotChangeSourceOrParents() {
        String content = "# 标题\n" + "设备检查说明。".repeat(90);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        var original = text(content, true);
        var rechunked = new DocumentStructureMapper(new Settings(Settings.defaults().parents(),
                new ChunkingSettings(100, 10, 200, 200), 100_000)).mapText(SCOPE, bytes, true, MODEL);
        var modelChanged = mapper.mapText(SCOPE, bytes, true, new EmbeddingProfile("offline", "other", "v2", 512, "cosine"));
        for (var changed : List.of(rechunked, modelChanged)) {
            assertThat(changed.identity().sourceVersionId()).isEqualTo(original.identity().sourceVersionId());
            assertThat(changed.parents()).isEqualTo(original.parents());
            assertThat(changed.identity().indexGenerationId()).isNotEqualTo(original.identity().indexGenerationId());
            assertThat(changed.children().get(0).chunkId()).isNotEqualTo(original.children().get(0).chunkId());
        }
    }

    @Test void rawBytesScopeAndParserAreVersioned() {
        var plain = text("正文\n", false);
        var crlf = text("正文\r\n", false);
        assertThat(plain.sourceText()).isEqualTo(crlf.sourceText());
        assertThat(plain.identity().sourceVersionId()).isNotEqualTo(crlf.identity().sourceVersionId());
        var v = plain.identity();
        var parserChanged = StructureIdentity.version(SCOPE, v.format(), v.byteHash(), v.textHash(), "new-parser",
                v.normalizationVersion(), v.sectionPolicy(), v.chunkingVersion(), v.enrichmentVersion(), MODEL);
        assertThat(parserChanged.sourceVersionId()).isNotEqualTo(v.sourceVersionId());
        var other = mapper.mapText(new Scope(UUID.randomUUID(), SCOPE.sourceId()), "正文\n".getBytes(StandardCharsets.UTF_8), false, MODEL);
        assertThat(other.parents().get(0).parentId()).isNotEqualTo(plain.parents().get(0).parentId());
    }

    @Test void markdownUsesRealHeadingOccurrencesAndSkipsNavigation() {
        var m = text("# 导航\n## 重复\n正文一\n```sh\n# 不是标题\n```\n## 重复\n正文二\n末节\n====\n正文三", true);
        assertThat(m.parents()).hasSize(3);
        assertThat(m.parents().get(0).headingPath()).containsExactly("导航", "重复");
        assertThat(m.parents().get(0).sourceText()).contains("# 不是标题");
        assertThat(m.parents().get(1).headingPath()).isEqualTo(m.parents().get(0).headingPath());
        assertThat(m.parents().get(1).parentId()).isNotEqualTo(m.parents().get(0).parentId());
        assertThat(m.parents().get(2).headingPath()).containsExactly("末节");
        assertThat(text("# 仅文本\n## 不分段\n正文", false).parents()).hasSize(1);
        assertThatThrownBy(() -> text("# 导航\n## 空节\n", true)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void pdfRetainsPhysicalPagesAcrossEmptyPage() throws Exception {
        var out = new ByteArrayOutputStream();
        try (var pdf = new PDDocument()) {
            for (String body : List.of("Chapter one", "", "Chapter three")) {
                var page = new PDPage();
                pdf.addPage(page);
                if (body.isEmpty()) continue;
                try (var stream = new PDPageContentStream(pdf, page)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    stream.newLineAtOffset(60, 700);
                    stream.showText(body);
                    stream.endText();
                }
            }
            pdf.save(out);
        }
        var parsed = new PdfPageTextParser().parse(out.toByteArray());
        var m = mapper.mapPdf(SCOPE, parsed, MODEL);
        assertThat(m.parents()).hasSize(2);
        assertThat(m.parents().stream().flatMap(p -> p.locations().stream()).map(s -> s.locator().physicalPageNumber()))
                .containsExactly(1, 3);
        for (var child : m.children()) {
            assertThat(child.locations()).hasSize(1);
            assertThat(m.parents().stream().filter(p -> p.parentId().equals(child.parentId())).findFirst().orElseThrow().locations().get(0).locator())
                    .isEqualTo(child.locations().get(0).locator());
        }
        assertThat(m.warnings()).contains("PDF_PAGES_ARE_NOT_SEMANTIC_CHAPTERS");
    }

    @Test void docxRetainsRepeatedHeadingsAndCellConditions() throws Exception {
        var out = new ByteArrayOutputStream();
        try (var doc = new XWPFDocument()) {
            for (String value : List.of("V", "未入账")) {
                var heading = doc.createParagraph();
                heading.setStyle("Heading1");
                heading.createRun().setText("设备操作");
                doc.createParagraph().createRun().setText("测试步骤 " + value);
            }
            var row = doc.createTable(1, 2).getRow(0);
            row.getCell(0).setText("V");
            row.getCell(1).setText("未入账");
            doc.write(out);
        }
        var parsed = new DocxStructureParser().parse(out.toByteArray());
        var m = mapper.mapDocx(SCOPE, parsed, MODEL);
        assertThat(m.parents().stream().filter(p -> p.headingPath().equals(List.of("设备操作")))).hasSize(2);
        for (String value : List.of("V", "未入账")) {
            assertThat(m.children().stream().flatMap(c -> c.locations().stream())
                    .filter(s -> s.locator().kind().equals("TABLE_CELL"))
                    .map(s -> m.sourceText().substring(s.startOffset(), s.endOffset()))).contains(value);
        }
        var bounded = small(200, 200).mapDocx(SCOPE, parsed, MODEL);
        for (var row : parsed.blocks().stream().filter(b -> b.kind().equals("TABLE_CELL")).collect(java.util.stream.Collectors.groupingBy(b -> b.locator().row())).values()) {
            int start = row.stream().mapToInt(DocxStructureParser.Block::startOffset).min().orElseThrow();
            int end = row.stream().mapToInt(DocxStructureParser.Block::endOffset).max().orElseThrow();
            assertThat(bounded.parents().stream().anyMatch(p -> p.startOffset() <= start && p.endOffset() >= end)).isTrue();
        }
    }

    @Test void longUnicodeRemainsExactAndWithinBudgets() {
        var m = small(200, 200).mapText(SCOPE, ("🚀中文操作步骤。".repeat(80)).getBytes(StandardCharsets.UTF_8), false, MODEL);
        for (var p : m.parents()) {
            assertThat(p.sourceText()).isEqualTo(m.sourceText().substring(p.startOffset(), p.endOffset()));
            assertThat(p.sourceText().codePointCount(0, p.sourceText().length())).isLessThanOrEqualTo(80);
            assertThat(p.estimatedTokens()).isLessThanOrEqualTo(100);
        }
        for (var c : m.children()) {
            assertThat(c.sourceText()).isEqualTo(m.sourceText().substring(c.startOffset(), c.endOffset()));
            assertThat(Character.isLowSurrogate(c.sourceText().charAt(0))).isFalse();
            assertThat(Character.isHighSurrogate(c.sourceText().charAt(c.sourceText().length()-1))).isFalse();
            assertThat(c.sourceText().codePointCount(0, c.sourceText().length())).isLessThanOrEqualTo(32);
            assertThat(c.estimatedTokens()).isLessThanOrEqualTo(40);
        }
    }

    @Test void documentWideBudgetsFailInsteadOfTruncating() {
        byte[] bytes = ("# 第一\n" + "正文。".repeat(30) + "\n# 第二\n" + "更多。".repeat(30)).getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> small(1, 200).mapText(SCOPE, bytes, true, MODEL)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> small(200, 1).mapText(SCOPE, bytes, true, MODEL)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsInvalidTextAtBoundary() {
        assertThatThrownBy(() -> mapper.mapText(SCOPE, new byte[]{(byte) 0xc3, 0x28}, false, MODEL)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> text("正文\u0000", false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> text(" \n", false)).isInstanceOf(IllegalArgumentException.class);
        assertThat(text("\uFEFF正文\r\n", false).sourceText()).isEqualTo("正文\n");
    }

    @Test void oversizedDocxUnitIsSplitExplicitly() {
        String value = "🚀参数条件。".repeat(35);
        var parsed = new DocxStructureParser.ParsedDocx("a".repeat(64), StructureIdentity.hash(value.getBytes(StandardCharsets.UTF_8)),
                "fixture-v1", "lf-v1", "DOCX_TEXT", value, List.of(new DocxStructureParser.Block("TABLE_CELL",
                new DocxStructureParser.Locator(0, 1, 1, 1), List.of(), null, null, 0, value.length())), List.of());
        var m = small(200, 200).mapDocx(SCOPE, parsed, MODEL);
        assertThat(m.parents()).hasSizeGreaterThan(1).allMatch(Parent::splitStructuralUnit);
        assertThat(m.warnings()).contains("OVERSIZE_DOCX_UNIT_SPLIT");
        assertThat(m.parents().stream().flatMap(p -> p.locations().stream())).allMatch(s -> s.locator().column() == 1);
    }

    @Test void oversizedCodeIsFlaggedWithoutInventingText() {
        var m = small(200, 200).mapText(SCOPE, ("# 示例\n```sh\n" + "echo 1234567890\n".repeat(25) + "```\n").getBytes(StandardCharsets.UTF_8), true, MODEL);
        assertThat(m.warnings()).contains("CODE_BLOCK_SPLIT_BY_BUDGET");
        assertThat(m.children()).anyMatch(Child::splitCodeBlock);
        for (var child : m.children()) assertThat(child.sourceText()).isEqualTo(m.sourceText().substring(child.startOffset(), child.endOffset()));
    }

    @Test void rejectsFalseHashCoverageAndSurrogateRanges() {
        String body = "🚀正文";
        String hash = StructureIdentity.hash(body.getBytes(StandardCharsets.UTF_8));
        for (var pages : List.of(List.of(new PdfPageTextParser.Page(1, 1, body.length(), "TEXT")),
                List.of(new PdfPageTextParser.Page(1, 2, body.length(), "TEXT")),
                List.of(new PdfPageTextParser.Page(2, 0, body.length(), "TEXT")),
                List.of(new PdfPageTextParser.Page(1, 0, body.length(), "EMPTY")))) {
            var parsed = new PdfPageTextParser.ParsedPdf("a".repeat(64), hash, "p-v1", "n-v1", "PDF_TEXT", body, pages, List.of());
            assertThatThrownBy(() -> mapper.mapPdf(SCOPE, parsed, MODEL)).isInstanceOf(IllegalArgumentException.class);
        }
        var parsed = new PdfPageTextParser.ParsedPdf("a".repeat(64), "b".repeat(64), "p-v1", "n-v1", "PDF_TEXT", body,
                List.of(new PdfPageTextParser.Page(1, 0, body.length(), "TEXT")), List.of());
        assertThatThrownBy(() -> mapper.mapPdf(SCOPE, parsed, MODEL)).isInstanceOf(IllegalArgumentException.class);
    }
}
