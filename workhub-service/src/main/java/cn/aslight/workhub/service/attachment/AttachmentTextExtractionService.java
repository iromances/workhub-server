package cn.aslight.workhub.service.attachment;

import cn.aslight.workhub.model.intake.IntakeAttachmentSummary;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 附件文本提取服务。
 */
@Service
public class AttachmentTextExtractionService {

    private static final Logger log = LoggerFactory.getLogger(AttachmentTextExtractionService.class);
    private static final int SUMMARY_TEXT_LENGTH = 8000;
    private static final int SUMMARY_ROWS = 120;
    private static final int SUMMARY_COLUMNS = 24;

    private enum ExtractionMode { SUMMARY, FULL }

    public AttachmentExtractionBatch extractSummaries(List<AttachmentService.AttachmentFileContext> attachments) {
        List<IntakeAttachmentSummary> summaries = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (attachments == null || attachments.isEmpty()) {
            log.debug("Attachment text extraction skipped because attachments are empty");
            return new AttachmentExtractionBatch(List.of(), List.of());
        }
        for (AttachmentService.AttachmentFileContext attachment : attachments) {
            if (attachment == null || isImage(attachment)) {
                if (attachment != null) {
                    log.debug("Attachment text extraction skipped for image attachment. fileName={}, contentType={}",
                            attachment.fileName(),
                            attachment.contentType());
                }
                continue;
            }
            try {
                log.debug("Attachment text extraction started. fileName={}, contentType={}",
                        attachment.fileName(),
                        attachment.contentType());
                String extractedText = extractText(attachment, ExtractionMode.SUMMARY);
                String normalized = normalizeText(extractedText);
                if ("rp".equals(fileExtension(attachment.fileName()))) {
                    warnings.add(attachment.fileName() + " 仅提取可编辑文字和文档条目名称，图片、交互及部分备注未识别，请结合其他附件核对");
                }
                if (normalized == null) {
                    warnings.add(attachment.fileName() + " 未提取到可读正文");
                    log.debug("Attachment text extraction produced empty text. fileName={}", attachment.fileName());
                    continue;
                }
                String summary = truncateSummary(normalized);
                summaries.add(new IntakeAttachmentSummary(
                        attachment.fileName(),
                        detectFileType(attachment),
                        summary
                ));
                log.debug("Attachment text extraction succeeded. fileName={}, extractedLength={}, truncatedLength={}",
                        attachment.fileName(),
                        normalized.length(),
                        summary.length());
            } catch (Exception ex) {
                log.warn("Failed to extract attachment text. id={}, errorType={}", attachment.id(), ex.getClass().getSimpleName());
                warnings.add(attachment.fileName() + " 提取失败: " + failureReason(ex));
            }
        }
        log.debug("Attachment text extraction finished. summaryCount={}, warnings={}", summaries.size(), warnings);
        return new AttachmentExtractionBatch(summaries, warnings);
    }

    /** MCP 在内存中提取可读全文，分段由调用方处理。图片、未知格式及解析失败通过 note 说明。 */
    public InMemoryAttachmentText extractTextInMemory(AttachmentService.AttachmentFileContext attachment) {
        if (attachment == null) {
            throw new IllegalArgumentException("附件不存在");
        }
        if (isImage(attachment)) {
            return new InMemoryAttachmentText(attachment.fileName(), detectFileType(attachment), true, null, false,
                    "图片附件不做文本提取；解析时的图片内容摘要在需求 structuredData.attachmentSummaries 中。");
        }
        try {
            String normalized = normalizeText(extractText(attachment));
            if (normalized == null) {
                return new InMemoryAttachmentText(attachment.fileName(), detectFileType(attachment), false, null, false,
                        "未提取到可读正文。");
            }
            return new InMemoryAttachmentText(attachment.fileName(), detectFileType(attachment), false,
                    normalized, false, null);
        } catch (IOException | InvalidFormatException | RuntimeException ex) {
            return new InMemoryAttachmentText(attachment.fileName(), detectFileType(attachment), false, null, false,
                    "文本提取失败：" + failureReason(ex));
        }
    }

    /** 内存提取结果；text 为空时以 note 说明原因。 */
    public record InMemoryAttachmentText(String fileName,
                                         String fileType,
                                         boolean image,
                                         String text,
                                         boolean truncated,
                                         String note) {
    }

    String extractText(AttachmentService.AttachmentFileContext attachment) throws IOException, InvalidFormatException {
        return extractText(attachment, ExtractionMode.FULL);
    }

    private String extractText(AttachmentService.AttachmentFileContext attachment, ExtractionMode mode)
            throws IOException, InvalidFormatException {
        String extension = fileExtension(attachment.fileName());
        byte[] content = resolveContent(attachment);
        return switch (extension) {
            case "rp" -> new AxureRpTextExtractor().extract(content, mode == ExtractionMode.SUMMARY);
            case "pdf" -> extractPdf(content);
            case "docx" -> extractDocx(content);
            case "doc" -> extractDoc(content);
            case "xlsx", "xls" -> extractWorkbook(content, mode);
            case "html", "htm" -> extractHtml(content);
            case "txt", "csv", "md", "json", "xml", "yaml", "yml", "log" -> new String(content, StandardCharsets.UTF_8);
            default -> throw new UnsupportedAttachmentTypeException();
        };
    }

    private byte[] resolveContent(AttachmentService.AttachmentFileContext attachment) throws IOException {
        if (attachment.fileContent() != null) {
            return attachment.fileContent();
        }
        if (attachment.storagePath() == null || attachment.storagePath().isBlank()) {
            throw new IOException("附件文件不存在");
        }
        if ("rp".equals(fileExtension(attachment.fileName()))) {
            try (InputStream input = Files.newInputStream(Path.of(attachment.storagePath()))) {
                return input.readNBytes(AxureRpTextExtractor.MAX_INPUT_BYTES + 1);
            }
        }
        return Files.readAllBytes(Path.of(attachment.storagePath()));
    }

    private String extractHtml(byte[] content) throws IOException {
        Document document;
        try (InputStream inputStream = new ByteArrayInputStream(content)) {
            document = Jsoup.parse(inputStream, null, "");
        }
        document.select("script, style, noscript, template").remove();
        return document.body() == null ? document.text() : document.body().text();
    }

    private String extractPdf(byte[] content) throws IOException {
        try (PDDocument document = Loader.loadPDF(content)) {
            PDFTextStripper stripper = new PDFTextStripper();
            return stripper.getText(document);
        }
    }

    private String extractDocx(byte[] content) throws IOException {
        try (InputStream inputStream = new ByteArrayInputStream(content);
             XWPFDocument document = new XWPFDocument(inputStream);
             XWPFWordExtractor extractor = new XWPFWordExtractor(document)) {
            return extractor.getText();
        }
    }

    private String extractDoc(byte[] content) throws IOException {
        try (InputStream inputStream = new ByteArrayInputStream(content);
             HWPFDocument document = new HWPFDocument(inputStream);
             WordExtractor extractor = new WordExtractor(document)) {
            return extractor.getText();
        }
    }

    private String extractWorkbook(byte[] content, ExtractionMode mode) throws IOException, InvalidFormatException {
        try (InputStream inputStream = new ByteArrayInputStream(content);
             Workbook workbook = WorkbookFactory.create(inputStream)) {
            DataFormatter formatter = new DataFormatter(Locale.CHINA);
            StringBuilder builder = new StringBuilder();
            int totalRows = 0;
            for (int sheetIndex = 0; sheetIndex < workbook.getNumberOfSheets(); sheetIndex++) {
                if (mode == ExtractionMode.SUMMARY && totalRows >= SUMMARY_ROWS) {
                    break;
                }
                Sheet sheet = workbook.getSheetAt(sheetIndex);
                builder.append("Sheet：").append(sheet.getSheetName()).append('\n');
                for (Row row : sheet) {
                    if (mode == ExtractionMode.SUMMARY && totalRows >= SUMMARY_ROWS) {
                        break;
                    }
                    String rowText = formatRow(row, formatter, mode);
                    if (rowText == null) {
                        continue;
                    }
                    builder.append(rowText).append('\n');
                    totalRows++;
                }
                builder.append('\n');
            }
            return builder.toString();
        }
    }

    private String formatRow(Row row, DataFormatter formatter, ExtractionMode mode) {
        List<String> values = new ArrayList<>();
        int previousColumn = -1;
        // 稀疏表只遍历已定义的单元格。连续空列在正文归一化后只占一个间隔。
        for (Cell cell : row) {
            int column = cell.getColumnIndex();
            if (mode == ExtractionMode.SUMMARY && column >= SUMMARY_COLUMNS) {
                break;
            }
            String value = formatter.formatCellValue(cell).trim();
            if (value.isEmpty()) {
                continue;
            }
            if (column > previousColumn + 1) {
                values.add("");
            }
            values.add(value);
            previousColumn = column;
        }
        if (values.isEmpty()) {
            return null;
        }
        if (values.size() == 2 && !values.get(0).isEmpty() && !values.get(1).isEmpty()) {
            return values.get(0) + "：" + values.get(1);
        }
        return String.join("\t", values);
    }

    private boolean isImage(AttachmentService.AttachmentFileContext attachment) {
        String contentType = attachment.contentType();
        if (contentType != null && contentType.startsWith("image/")) {
            return true;
        }
        String extension = fileExtension(attachment.fileName());
        return "png".equals(extension)
                || "jpg".equals(extension)
                || "jpeg".equals(extension)
                || "gif".equals(extension)
                || "bmp".equals(extension)
                || "webp".equals(extension);
    }

    private String detectFileType(AttachmentService.AttachmentFileContext attachment) {
        String extension = fileExtension(attachment.fileName());
        if (!extension.isEmpty()) {
            return extension.toUpperCase(Locale.ROOT);
        }
        return attachment.contentType() == null ? "UNKNOWN" : attachment.contentType();
    }

    private String fileExtension(String fileName) {
        if (fileName == null) {
            return "";
        }
        int index = fileName.lastIndexOf('.');
        if (index < 0 || index == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(index + 1).toLowerCase(Locale.ROOT);
    }

    private String normalizeText(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.replace("\r", "")
                .replace('\u0000', ' ')
                .replaceAll("[ \\t]+", " ")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
        return normalized.isEmpty() ? null : normalized;
    }

    private String truncateSummary(String value) {
        if (value.length() <= SUMMARY_TEXT_LENGTH) {
            return value;
        }
        return value.substring(0, SUMMARY_TEXT_LENGTH) + "\n\n[已截断，保留前 " + SUMMARY_TEXT_LENGTH + " 个字符]";
    }

    /** 文件系统和第三方解析器的异常可能包含存储路径或附件片段。 */
    private String failureReason(Exception ex) {
        return ex instanceof UnsupportedAttachmentTypeException ? ex.getMessage() : "无法读取或解析附件，请检查文件格式、完整性和大小。";
    }

    private static final class UnsupportedAttachmentTypeException extends IllegalArgumentException {
        UnsupportedAttachmentTypeException() {
            super("暂不支持的附件类型");
        }
    }

    public record AttachmentExtractionBatch(List<IntakeAttachmentSummary> summaries,
                                            List<String> warnings) {
    }
}
