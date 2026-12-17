package cn.aslight.workhub.service.attachment;

import cn.aslight.workhub.model.intake.IntakeAttachmentSummary;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AttachmentTextExtractionServiceTest {

    private final AttachmentTextExtractionService service = new AttachmentTextExtractionService();

    @TempDir
    Path tempDir;

    @Test
    void extractSummaries_shouldReadPdfDocxAndXlsx() throws Exception {
        Path pdf = createPdf(tempDir.resolve("approval.pdf"), "Approval Code: A-001\nRequirement Name: PDF requirement");
        Path docx = createDocx(tempDir.resolve("requirement.docx"), "需求简介：Word 正文\n预估工时：2d");
        Path xlsx = createXlsx(tempDir.resolve("plan.xlsx"));

        List<AttachmentService.AttachmentFileContext> contexts = List.of(
                new AttachmentService.AttachmentFileContext(1L, "附件", pdf.getFileName().toString(), pdf.toString(), "application/pdf"),
                new AttachmentService.AttachmentFileContext(2L, "附件", docx.getFileName().toString(), docx.toString(), "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
                new AttachmentService.AttachmentFileContext(3L, "附件", xlsx.getFileName().toString(), xlsx.toString(), "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
        );

        AttachmentTextExtractionService.AttachmentExtractionBatch batch = service.extractSummaries(contexts);

        assertEquals(3, batch.summaries().size());
        assertTrue(batch.warnings().isEmpty());

        IntakeAttachmentSummary pdfSummary = batch.summaries().get(0);
        assertEquals("PDF", pdfSummary.fileType());
        assertTrue(pdfSummary.summaryText().contains("Approval Code: A-001"));

        IntakeAttachmentSummary docxSummary = batch.summaries().get(1);
        assertEquals("DOCX", docxSummary.fileType());
        assertTrue(docxSummary.summaryText().contains("需求简介：Word 正文"));

        IntakeAttachmentSummary xlsxSummary = batch.summaries().get(2);
        assertEquals("XLSX", xlsxSummary.fileType());
        assertTrue(xlsxSummary.summaryText().contains("Sheet：排期"));
        assertTrue(xlsxSummary.summaryText().contains("负责人：admin"));
    }

    @Test
    void readsFullDocxButKeepsSummaryCharacterBudget() throws IOException {
        String body = "需求正文".repeat(2000) + "请核对最后一条验收规则";
        Path file = createDocx(tempDir.resolve("long.docx"), body);
        var attachment = context("long.docx", Files.readAllBytes(file));

        var full = service.extractTextInMemory(attachment);
        assertEquals(body, full.text());
        assertFalse(full.truncated());
        assertNull(full.note());

        var summary = service.extractSummaries(List.of(attachment)).summaries().getFirst();
        assertEquals("需求正文".repeat(2000) + "\n\n[已截断，保留前 8000 个字符]", summary.summaryText());
    }

    @Test
    void readsAllSheetsRowsAndColumnsButKeepsSummaryWorkbookBudget() throws IOException {
        var output = new ByteArrayOutputStream();
        try (Workbook workbook = new XSSFWorkbook()) {
            var sheet = workbook.createSheet("第一张表");
            for (int index = 0; index < 121; index++) {
                sheet.createRow(index).createCell(0).setCellValue("第" + (index + 1) + "行");
            }
            sheet.getRow(0).createCell(23).setCellValue("第24列");
            sheet.getRow(0).createCell(24).setCellValue("第25列");
            workbook.createSheet("第二张表").createRow(120).createCell(24).setCellValue("跨表末尾");
            workbook.write(output);
        }
        var attachment = context("large.xlsx", output.toByteArray());

        var full = service.extractTextInMemory(attachment);
        assertFalse(full.truncated());
        assertTrue(full.text().contains("第24列 第25列"));
        assertTrue(full.text().contains("第121行"));
        assertTrue(full.text().contains("Sheet：第二张表"));
        assertTrue(full.text().endsWith("跨表末尾"));

        String summary = service.extractSummaries(List.of(attachment)).summaries().getFirst().summaryText();
        assertTrue(summary.contains("第24列"));
        assertTrue(summary.endsWith("第120行"));
        assertFalse(summary.contains("第25列"));
        assertFalse(summary.contains("第121行"));
        assertFalse(summary.contains("第二张表"));
    }

    @Test
    void returnsSafeNotesForUnsupportedEmptyMissingAndMalformedAttachments() {
        var image = service.extractTextInMemory(context("photo.png", new byte[0]));
        assertTrue(image.image());
        assertNull(image.text());
        assertTrue(service.extractTextInMemory(context("archive.unknown", new byte[0])).note().contains("暂不支持"));
        assertTrue(service.extractTextInMemory(context("empty.txt", new byte[0])).note().contains("未提取到可读正文"));

        var missing = new AttachmentService.AttachmentFileContext(
                99L, "附件", "memo.txt", tempDir.resolve("private-location.txt").toString(), "text/plain");
        var failure = service.extractTextInMemory(missing);
        assertNull(failure.text());
        assertTrue(failure.note().contains("提取失败"));
        assertFalse(failure.note().contains("private-location"));
        assertFalse(service.extractSummaries(List.of(missing)).warnings().getFirst().contains("private-location"));

        var corrupt = service.extractTextInMemory(context("broken.docx", new byte[0]));
        assertNull(corrupt.text());
        assertTrue(corrupt.note().contains("提取失败"));
    }

    @Test
    void extractSummaries_shouldSkipImages() {
        List<AttachmentService.AttachmentFileContext> contexts = List.of(
                new AttachmentService.AttachmentFileContext(9L, "截图", "approval.png", tempDir.resolve("approval.png").toString(), "image/png")
        );

        AttachmentTextExtractionService.AttachmentExtractionBatch batch = service.extractSummaries(contexts);

        assertTrue(batch.summaries().isEmpty());
        assertTrue(batch.warnings().isEmpty());
    }

    @Test
    void extractSummaries_shouldReadHtmlVisibleText() throws IOException {
        Path html = tempDir.resolve("资金方管理_带注释.html");
        Files.writeString(html, """
                <!doctype html>
                <html lang="zh-CN">
                <head>
                  <meta charset="UTF-8">
                  <style>.hidden { display: none; }</style>
                  <script>window.secret = '不应提取的脚本';</script>
                </head>
                <body>
                  <h1>资金方管理</h1>
                  <p>新增资金方时必须填写资金方编码。</p>
                  <table><tr><th>字段</th><th>说明</th></tr><tr><td>状态</td><td>启用或停用</td></tr></table>
                </body>
                </html>
                """, java.nio.charset.StandardCharsets.UTF_8);
        AttachmentService.AttachmentFileContext context = new AttachmentService.AttachmentFileContext(
                10L, "附件", html.getFileName().toString(), html.toString(), "text/html");

        AttachmentTextExtractionService.AttachmentExtractionBatch batch = service.extractSummaries(List.of(context));

        assertEquals(1, batch.summaries().size());
        assertTrue(batch.warnings().isEmpty());
        IntakeAttachmentSummary summary = batch.summaries().getFirst();
        assertEquals("HTML", summary.fileType());
        assertTrue(summary.summaryText().contains("资金方管理"));
        assertTrue(summary.summaryText().contains("新增资金方时必须填写资金方编码。"));
        assertTrue(summary.summaryText().contains("状态 启用或停用"));
        assertFalse(summary.summaryText().contains("不应提取的脚本"));
        assertFalse(summary.summaryText().contains(".hidden"));
    }

    @Test
    void extractSummaries_shouldReadDatabaseContentWithoutLocalPath() {
        byte[] content = "需求名称：数据库附件\n审批编号：REQ-001".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        AttachmentService.AttachmentFileContext context = new AttachmentService.AttachmentFileContext(
                11L,
                "附件",
                "requirement.txt",
                null,
                "text/plain",
                content,
                (long) content.length,
                null
        );

        AttachmentTextExtractionService.AttachmentExtractionBatch batch = service.extractSummaries(List.of(context));

        assertEquals(1, batch.summaries().size());
        assertTrue(batch.warnings().isEmpty());
        assertTrue(batch.summaries().getFirst().summaryText().contains("审批编号：REQ-001"));
    }

    private AttachmentService.AttachmentFileContext context(String name, byte[] content) {
        return new AttachmentService.AttachmentFileContext(
                1L, "附件", name, null, "application/octet-stream", content, (long) content.length, null);
    }

    private Path createPdf(Path path, String text) throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                stream.newLineAtOffset(50, 700);
                for (String line : text.split("\n")) {
                    stream.showText(line);
                    stream.newLineAtOffset(0, -18);
                }
                stream.endText();
            }
            document.save(path.toFile());
        }
        return path;
    }

    private Path createDocx(Path path, String text) throws IOException {
        try (XWPFDocument document = new XWPFDocument();
             OutputStream outputStream = Files.newOutputStream(path)) {
            for (String line : text.split("\n")) {
                XWPFParagraph paragraph = document.createParagraph();
                paragraph.createRun().setText(line);
            }
            document.write(outputStream);
        }
        return path;
    }

    private Path createXlsx(Path path) throws IOException {
        try (Workbook workbook = new XSSFWorkbook();
             OutputStream outputStream = Files.newOutputStream(path)) {
            var sheet = workbook.createSheet("排期");
            var row0 = sheet.createRow(0);
            row0.createCell(0).setCellValue("负责人");
            row0.createCell(1).setCellValue("admin");
            var row1 = sheet.createRow(1);
            row1.createCell(0).setCellValue("计划完成时间");
            row1.createCell(1).setCellValue("2026/03/31");
            workbook.write(outputStream);
        }
        return path;
    }
}
