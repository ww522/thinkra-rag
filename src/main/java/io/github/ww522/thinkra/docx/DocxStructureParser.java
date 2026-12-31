package io.github.ww522.thinkra.docx;

import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.ooxml.POIXMLException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.poifs.filesystem.FileMagic;
import org.apache.poi.xwpf.usermodel.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipInputStream;

/** E07独立DOCX正文原型；未注册Bean，未接上传/索引，不计算Word页码。 */
public final class DocxStructureParser {
    public record Limits(int maxBytes, int maxInflatedBytes, int maxEntries, int maxBlocks, int maxTextChars) {
        public Limits {
            if (maxBytes < 1 || maxInflatedBytes < 1 || maxEntries < 1 || maxBlocks < 1 || maxTextChars < 1) {
                throw new IllegalArgumentException("DOCX解析上限必须为正数。");
            }
        }
        public static Limits defaults() { return new Limits(10 * 1024 * 1024, 25 * 1024 * 1024, 2000, 2000, 100_000); }
    }

    public enum Code {
        DOCX_INVALID, DOCX_ENCRYPTED_OR_LEGACY, DOCX_UNSUPPORTED_STRUCTURE, DOCX_EMPTY,
        DOCX_TOO_LARGE, DOCX_PACKAGE_TOO_LARGE, DOCX_TOO_MANY_ENTRIES, DOCX_TOO_MANY_BLOCKS, DOCX_TEXT_TOO_LARGE
    }

    public static final class ParseException extends IllegalArgumentException {
        private final Code code;
        public ParseException(Code code, String message) { super(message); this.code = code; }
        public Code code() { return code; }
    }

    /** bodyIndex从0开始，表格号/行/列从1开始；正文段落后三项为null。 */
    public record Locator(int bodyIndex, Integer tableIndex, Integer row, Integer column) {}
    public record Block(String kind, Locator locator, List<String> headingPath,
                        String listId, Integer listLevel, int startOffset, int endOffset) {
        public Block { headingPath = List.copyOf(headingPath); }
    }
    public record ParsedDocx(String byteHash, String textHash, String parserVersion, String normalizationVersion,
                             String extractionKind, String sourceText, List<Block> blocks, List<String> warnings) {
        public ParsedDocx { blocks = List.copyOf(blocks); warnings = List.copyOf(warnings); }
    }

    private static final String MAIN_TYPE = "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml";
    private final Limits limits;
    public DocxStructureParser() { this(Limits.defaults()); }
    public DocxStructureParser(Limits limits) { this.limits = limits; }

    public ParsedDocx parse(byte[] bytes) {
        if (bytes == null || bytes.length < 8) {
            throw new ParseException(Code.DOCX_INVALID, "文件不是可读取的DOCX。");
        }
        if (bytes.length > limits.maxBytes()) {
            throw new ParseException(Code.DOCX_TOO_LARGE, "DOCX超过原型文件大小上限。");
        }
        FileMagic magic = FileMagic.valueOf(bytes);
        if (magic == FileMagic.OLE2) {
            throw new ParseException(Code.DOCX_ENCRYPTED_OR_LEGACY, "不支持加密Office容器或旧版DOC，请提供未加密DOCX。");
        }
        if (magic != FileMagic.OOXML) {
            throw new ParseException(Code.DOCX_INVALID, "文件内容不是DOCX格式。");
        }
        validateZipBudget(bytes);
        try (OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(bytes))) {
            if (pkg.getPartsByContentType(MAIN_TYPE).size() != 1) {
                throw new ParseException(Code.DOCX_INVALID, "文件不是普通DOCX文档，不支持宏/模板或其他Office格式。");
            }
            try (XWPFDocument document = new XWPFDocument(pkg)) {
                // getText()会附加脚注文字；首版不把没有正文locator的附注混入可引用正文。
                if (!document.getFootnotes().isEmpty() || !document.getEndnotes().isEmpty()) {
                    throw new ParseException(Code.DOCX_UNSUPPORTED_STRUCTURE, "首版不支持脚注或尾注文档，不能可靠映射为正文位置。");
                }
                Extraction extraction = new Extraction();
                if (!document.getHeaderList().isEmpty() || !document.getFooterList().isEmpty()) {
                    extraction.warnings.add("NON_BODY_CONTENT_NOT_EXTRACTED");
                }
                if (!document.getAllPictures().isEmpty()) {
                    extraction.warnings.add("IMAGE_TEXT_NOT_EXTRACTED");
                }
                int tableIndex = 0;
                List<IBodyElement> body = document.getBodyElements();
                for (int bodyIndex = 0; bodyIndex < body.size(); bodyIndex++) {
                    IBodyElement element = body.get(bodyIndex);
                    if (element instanceof XWPFParagraph paragraph) {
                        extraction.paragraph(paragraph, document, bodyIndex);
                    } else if (element instanceof XWPFTable table) {
                        extraction.table(table, bodyIndex, ++tableIndex);
                    } else {
                        throw new ParseException(Code.DOCX_UNSUPPORTED_STRUCTURE, "正文含首版不支持的结构，请另存为基础段落或表格。");
                    }
                }
                if (extraction.text.toString().isBlank()) {
                    throw new ParseException(Code.DOCX_EMPTY, "DOCX没有可检索的正文文字，图片内容未执行OCR。");
                }
                String text = extraction.text.toString();
                return new ParsedDocx(hash(bytes), hash(text.getBytes(StandardCharsets.UTF_8)),
                        "poi-6.0.0-body-structure-v1", "docx-body-lf-strip-tabletabs-v1", "DOCX_TEXT", text,
                        extraction.blocks, List.copyOf(extraction.warnings));
            }
        } catch (InvalidFormatException | IOException | POIXMLException unreadable) {
            throw new ParseException(Code.DOCX_INVALID, "DOCX损坏、压缩包不安全或无法读取。");
        }
    }

    /** 信任边界校验解压总量，不修改POI的进程级ZIP安全阈值。 */
    private void validateZipBudget(byte[] bytes) {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            int entries = 0;
            long total = 0;
            byte[] buffer = new byte[8192];
            while (zip.getNextEntry() != null) {
                if (++entries > limits.maxEntries()) {
                    throw new ParseException(Code.DOCX_TOO_MANY_ENTRIES, "DOCX压缩包条目过多。");
                }
                int count;
                while ((count = zip.read(buffer)) != -1) {
                    total += count;
                    if (total > limits.maxInflatedBytes()) {
                        throw new ParseException(Code.DOCX_PACKAGE_TOO_LARGE, "DOCX解压内容超过原型上限。");
                    }
                }
            }
        } catch (IOException invalid) {
            throw new ParseException(Code.DOCX_INVALID, "DOCX压缩包无法读取。");
        }
    }

    private final class Extraction {
        private final StringBuilder text = new StringBuilder();
        private final List<Block> blocks = new ArrayList<>();
        private final String[] headings = new String[9];
        private final Set<String> warnings = new LinkedHashSet<>(List.of("PAGINATION_NOT_COMPUTED",
                "FIELDS_REVISIONS_AND_TEXTBOXES_NOT_RENDERED", "STYLE_INHERITANCE_NOT_RESOLVED"));

        private void paragraph(XWPFParagraph paragraph, XWPFDocument document, int index) {
            String content = normalize(paragraph.getText());
            Integer headingLevel = null;
            if (paragraph.getCTP().isSetPPr() && paragraph.getCTP().getPPr().isSetOutlineLvl()) {
                int level = paragraph.getCTP().getPPr().getOutlineLvl().getVal().intValue();
                if (level >= 0 && level < 9) headingLevel = level;
            } else if (paragraph.getStyle() != null && paragraph.getStyle().matches("Heading[1-9]")) {
                headingLevel = paragraph.getStyle().charAt(7) - '1';
            }
            BigInteger numId = paragraph.getNumID();
            BigInteger numLevel = paragraph.getNumIlvl();
            XWPFStyle style = document.getStyles() == null ? null : document.getStyles().getStyle(paragraph.getStyle());
            if (numId == null && style != null && style.getCTStyle().isSetPPr() && style.getCTStyle().getPPr().isSetNumPr()) {
                var num = style.getCTStyle().getPPr().getNumPr();
                if (num.isSetNumId()) numId = num.getNumId().getVal();
                if (num.isSetIlvl()) numLevel = num.getIlvl().getVal();
            }
            // OOXML numId=0表示显式取消编号，不能再按列表项输出。
            if (BigInteger.ZERO.equals(numId)) { numId = null; numLevel = null; }
            if (headingLevel != null && !content.isEmpty()) {
                headings[headingLevel] = content;
                Arrays.fill(headings, headingLevel + 1, headings.length, null);
            }
            if (numId != null) warnings.add("LIST_LABELS_NOT_RENDERED");
            append(content, content.isEmpty() || text.isEmpty() ? "" : "\n\n",
                    headingLevel != null ? "HEADING" : numId != null ? "LIST_ITEM" : "PARAGRAPH",
                    new Locator(index, null, null, null), numId == null ? null : numId.toString(),
                    numId == null ? null : numLevel == null ? 0 : numLevel.intValue());
        }

        private void table(XWPFTable table, int bodyIndex, int tableIndex) {
            int columns = table.getRows().isEmpty() ? 0 : table.getRow(0).getTableCells().size();
            for (int rowIndex = 0; rowIndex < table.getRows().size(); rowIndex++) {
                XWPFTableRow row = table.getRow(rowIndex);
                if (row.getTableCells().size() != columns
                        || row.getCtRow().isSetTrPr() && (row.getCtRow().getTrPr().sizeOfGridBeforeArray() > 0
                        || row.getCtRow().getTrPr().sizeOfGridAfterArray() > 0)) {
                    throw new ParseException(Code.DOCX_UNSUPPORTED_STRUCTURE, "首版不支持不规则表格行或缺省网格。");
                }
                for (int column = 0; column < columns; column++) {
                    XWPFTableCell cell = row.getCell(column);
                    var properties = cell.getCTTc().getTcPr();
                    if (!cell.getTables().isEmpty() || properties != null && (properties.isSetVMerge() || properties.isSetHMerge()
                            || properties.isSetGridSpan() && properties.getGridSpan().getVal().compareTo(BigInteger.ONE) > 0)) {
                        throw new ParseException(Code.DOCX_UNSUPPORTED_STRUCTURE, "首版不支持合并单元格或嵌套表格。");
                    }
                    String content = normalize(String.join("\n", cell.getParagraphs().stream().map(XWPFParagraph::getText).toList()));
                    String separator = rowIndex == 0 && column == 0 ? text.isEmpty() ? "" : "\n\n" : column == 0 ? "\n" : "\t";
                    append(content, separator, "TABLE_CELL", new Locator(bodyIndex, tableIndex, rowIndex + 1, column + 1), null, null);
                }
            }
            warnings.add("CELL_PARAGRAPH_FORMATTING_NOT_RETAINED");
        }

        private void append(String content, String separator, String kind, Locator locator, String listId, Integer listLevel) {
            if (blocks.size() >= limits.maxBlocks()) {
                throw new ParseException(Code.DOCX_TOO_MANY_BLOCKS, "DOCX正文块超过原型上限。");
            }
            if ((long) text.length() + separator.length() + content.length() > limits.maxTextChars()) {
                throw new ParseException(Code.DOCX_TEXT_TOO_LARGE, "DOCX提取正文超过原型字符上限。");
            }
            text.append(separator);
            int start = text.length();
            text.append(content);
            blocks.add(new Block(kind, locator, Arrays.stream(headings).filter(s -> s != null).toList(),
                    listId, listLevel, start, text.length()));
        }
    }

    private static String normalize(String text) { return text.replace("\r\n", "\n").replace('\r', '\n').strip(); }
    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
