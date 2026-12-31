package io.github.ww522.thinkra.pdf;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** E06独立解析原型：未注册为Bean，未接上传、索引或模型。位置只对应版本化提取正文。 */
public final class PdfPageTextParser {
    public record Limits(int maxBytes, int maxPages, int maxTextChars) {
        public Limits {
            if (maxBytes < 1 || maxPages < 1 || maxTextChars < 1) {
                throw new IllegalArgumentException("PDF解析上限必须为正数。");
            }
        }

        public static Limits defaults() {
            return new Limits(10 * 1024 * 1024, 100, 100_000);
        }
    }

    public enum Code {
        PDF_INVALID, PDF_TOO_LARGE, PDF_TOO_MANY_PAGES, PDF_TEXT_TOO_LARGE,
        PDF_ENCRYPTED, PDF_NON_TEXT_PAGE, PDF_EMPTY
    }

    public static final class ParseException extends IllegalArgumentException {
        private final Code code;
        private final Integer pageNumber;

        public ParseException(Code code, String message, Integer pageNumber) {
            super(message);
            this.code = code;
            this.pageNumber = pageNumber;
        }

        public Code code() { return code; }
        public Integer pageNumber() { return pageNumber; }
    }

    /** EMPTY页范围为[start,start)，不注入伪造页码或标题。 */
    public record Page(int physicalPageNumber, int startOffset, int endOffset, String status) {}

    public record ParsedPdf(String byteHash, String textHash, String parserVersion,
                            String normalizationVersion, String extractionKind, String sourceText,
                            List<Page> pages, List<String> warnings) {
        public ParsedPdf {
            pages = List.copyOf(pages);
            warnings = List.copyOf(warnings);
        }
    }

    private final Limits limits;

    public PdfPageTextParser() { this(Limits.defaults()); }

    public PdfPageTextParser(Limits limits) { this.limits = limits; }

    public ParsedPdf parse(byte[] bytes) {
        if (bytes == null || bytes.length < 5) {
            throw new ParseException(Code.PDF_INVALID, "文件不是可读取的PDF。", null);
        }
        if (bytes.length > limits.maxBytes()) {
            throw new ParseException(Code.PDF_TOO_LARGE, "PDF超过原型文件大小上限。", null);
        }
        if (!new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")) {
            throw new ParseException(Code.PDF_INVALID, "文件内容不是PDF格式。", null);
        }
        try (PDDocument document = Loader.loadPDF(bytes)) {
            // 即使空密码能打开，也不将加密文件视为可导入资料。
            if (document.isEncrypted()) {
                throw new ParseException(Code.PDF_ENCRYPTED, "首版不支持加密PDF。", null);
            }
            if (document.getNumberOfPages() > limits.maxPages()) {
                throw new ParseException(Code.PDF_TOO_MANY_PAGES, "PDF超过原型页数上限。", null);
            }
            StringBuilder source = new StringBuilder();
            List<Page> pages = new ArrayList<>();
            boolean hasGraphics = false;
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                PageStripper stripper = new PageStripper();
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                stripper.setSortByPosition(true);
                stripper.setLineSeparator("\n");
                stripper.setPageStart("");
                stripper.setPageEnd("");
                BoundedTextWriter output = new BoundedTextWriter(limits.maxTextChars() - source.length(), page);
                stripper.writeText(document, output);
                String text = output.text.toString().replace("\r\n", "\n").replace('\r', '\n').strip();
                if (text.isBlank() && stripper.hasPainting) {
                    throw new ParseException(Code.PDF_NON_TEXT_PAGE,
                            "第" + page + "页含图片、图形或不可提取文字，无法按全文成功处理。", page);
                }
                if (!text.isEmpty() && !source.isEmpty()) {
                    source.append("\n\n");
                }
                if ((long) source.length() + text.length() > limits.maxTextChars()) {
                    throw new ParseException(Code.PDF_TEXT_TOO_LARGE, "提取正文超过原型字符上限。", page);
                }
                int start = source.length();
                source.append(text);
                pages.add(new Page(page, start, source.length(), text.isEmpty() ? "EMPTY" : "TEXT"));
                hasGraphics |= stripper.hasGraphics;
            }
            if (source.isEmpty()) {
                throw new ParseException(Code.PDF_EMPTY, "PDF没有可检索正文。", null);
            }
            List<String> warnings = new ArrayList<>(List.of("READING_ORDER_UNVERIFIED", "TABLE_STRUCTURE_NOT_EXTRACTED"));
            if (hasGraphics) {
                warnings.add("GRAPHICS_AND_IMAGE_TEXT_NOT_EXTRACTED");
            }
            return new ParsedPdf(hash(bytes), hash(source.toString().getBytes(StandardCharsets.UTF_8)),
                    "pdfbox-3.0.8-page-text-sort-position-v1", "pdf-page-lf-strip-join2lf-v1", "PDF_TEXT",
                    source.toString(), pages, warnings);
        } catch (InvalidPasswordException encrypted) {
            throw new ParseException(Code.PDF_ENCRYPTED, "首版不支持加密PDF。", null);
        } catch (IOException unreadable) {
            throw new ParseException(Code.PDF_INVALID, "PDF损坏或无法读取。", null);
        }
    }

    /** 观察绘制指令以区分纯空页与无法抽字的内容页；不是扫描件/OCR分类器。 */
    private static final class PageStripper extends PDFTextStripper {
        private static final Set<String> GRAPHICS = Set.of("Do", "sh", "S", "s", "f", "F", "f*", "B", "B*", "b", "b*");
        private static final Set<String> TEXT = Set.of("Tj", "TJ", "'", "\"");
        private boolean hasPainting;
        private boolean hasGraphics;

        private PageStripper() throws IOException { super(); }

        @Override
        protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
            hasGraphics |= GRAPHICS.contains(operator.getName());
            hasPainting |= hasGraphics || TEXT.contains(operator.getName());
            super.processOperator(operator, operands);
        }
    }

    /** 在PDFBox写出正文时限制大小，避免先创建无界提取字符串再检查。 */
    private static final class BoundedTextWriter extends Writer {
        private final StringBuilder text = new StringBuilder();
        private final int maxChars;
        private final int page;

        private BoundedTextWriter(int maxChars, int page) { this.maxChars = maxChars; this.page = page; }

        @Override
        public void write(char[] buffer, int offset, int length) {
            if ((long) text.length() + length > maxChars) {
                throw new ParseException(Code.PDF_TEXT_TOO_LARGE, "提取正文超过原型字符上限。", page);
            }
            text.append(buffer, offset, length);
        }

        @Override public void flush() {}
        @Override public void close() {}
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
