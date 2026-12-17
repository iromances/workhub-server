package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.attachment.AttachmentMapper;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.attachment.AttachmentTextExtractionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static cn.aslight.workhub.service.attachment.AttachmentService.sha256;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpIntakeAttachmentReaderTest {
    private static final int CHUNK_SIZE = 64 * 1024;
    private static final byte[] IMAGE = Base64.getDecoder().decode("13812345678A");
    private final ObjectMapper json = new ObjectMapper();
    private final AttachmentMapper attachments = mock(AttachmentMapper.class);
    private final McpExternalOutputMasker external = new McpExternalOutputMasker(null);
    private final McpIntakeAttachmentReader reader = new McpIntakeAttachmentReader(
            new AttachmentService(attachments), new AttachmentTextExtractionService(), json);

    @Test
    void pagesDirectoryAndReadsSelectedMembersByTheirOriginalIndices() throws IOException {
        store("原型.ZIP", archive(new byte[]{1, 2, 3}));
        var first = read(args().put("limit", 2));
        assertEquals("entries", first.path("unit").asText());
        assertEquals(5, first.path("total").asInt());
        assertTrue(first.at("/entries/0/directory").asBoolean());
        assertEquals("材料/说明.docx", first.at("/entries/1/name").asText());
        assertEquals(2, first.path("nextOffset").asInt());
        assertTrue(first.path("truncated").asBoolean());
        var rest = read(args().put("offset", first.path("nextOffset").asInt()));
        assertTrue(rest.path("complete").asBoolean());
        assertEquals(3, rest.path("entries").size());
        assertEquals(2, rest.at("/entries/0/entryIndex").asInt());

        var doc = read(args().put("entryIndex", 1));
        assertEquals("DOCX", doc.path("fileType").asText());
        assertEquals("正文".repeat(4100) + "末尾", doc.path("text").asText());
        assertEquals("可见内容", read(args().put("entryIndex", 2)).path("text").asText());
        var image = read(args().put("entryIndex", 3));
        assertTrue(image.path("image").asBoolean());
        assertFalse(image.has("text"));
        assertTrue(image.hasNonNull("note"));
        assertTrue(read(args().put("entryIndex", 4)).path("note").asText().contains("暂不支持"));
        assertThrows(IllegalArgumentException.class, () -> read(args().put("entryIndex", 0)));
        assertThrows(IllegalArgumentException.class, () -> read(args().put("entryIndex", 5)));
        assertThrows(IllegalArgumentException.class, () -> read(args().put("offset", 6)));
        assertThrows(IllegalArgumentException.class, () -> read(args().put("entryIndex", 3).put("offset", 1)));
    }

    @Test
    void prefersOfficeExtensionOverGenericZipMimeAndUsesMimeWhenExtensionIsAbsent() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var doc = new XWPFDocument()) {
            doc.createParagraph().createRun().setText("产品方案正文");
            doc.write(bytes);
        }
        var attachment = store("产品方案.DOCX", bytes.toByteArray());
        attachment.setContentType("application/zip");
        var text = read(args().putNull("intakeId"));
        assertEquals("产品方案正文", text.path("text").asText());
        assertFalse(text.has("entries"));
        attachment.setFileName("压缩包");
        assertTrue(read(args()).path("entries").isArray());
    }

    @Test
    void reassemblesOriginalAndMembersWithoutMaskingBinaryOrConfusingTheirDigests() throws IOException {
        byte[] binary = new byte[2 * CHUNK_SIZE + 37];
        new Random(42).nextBytes(binary);
        byte[] zip = archive(binary);
        store("材料.zip", zip);
        assertDownload(args(), zip, zip);
        assertDownload(args().put("entryIndex", 4), zip, binary);
        // 这组图片字节编码后包含类似手机号的连续数字，原件分块不能被二次脱敏。
        assertDownload(args().put("entryIndex", 3), zip, IMAGE);
    }

    @Test
    void damagedZipCanStillBeDownloadedAsStored() {
        byte[] broken = "PK损坏".getBytes(UTF_8);
        store("损坏.zip", broken);
        assertThrows(IllegalArgumentException.class, () -> read(args()));
        assertDownload(args(), broken, broken);
    }

    @Test
    void countsUnicodeCodePointsAndMasksSensitiveTextBeforeSplittingPages() {
        String content = "前😀13812345678尾";
        store("正文.txt", content.getBytes(UTF_8));
        assertEquals(content, read(json.createObjectNode().put("attachmentId", "5")).path("text").asText());
        var emoji = read(args().put("offset", 1).put("limit", 1));
        assertEquals("😀", emoji.path("text").asText());
        assertEquals("codePoints", emoji.path("unit").asText());
        assertEquals(14, emoji.path("total").asInt());
        assertEquals(2, emoji.path("nextOffset").asInt());
        var first = reader.read(args().put("limit", 6), false, external).fields();
        var second = reader.read(args().put("offset", first.path("nextOffset").asInt()), false, external).fields();
        assertEquals("前😀138****5678尾", first.path("text").asText() + second.path("text").asText());
        assertTrue(second.path("complete").asBoolean());
        assertEquals("", read(args().put("offset", 14)).path("text").asText());
        assertThrows(IllegalArgumentException.class, () -> read(args().put("offset", 15)));
    }

    @Test
    void rejectsInvalidByteRangesAndEntryIndexOnPlainFiles() {
        store("原件.txt", "甲乙".getBytes(UTF_8));
        assertArrayEquals("乙".getBytes(UTF_8), Base64.getDecoder().decode(
                download(args().put("offset", 3).put("limit", 3)).path("content").asText()));
        assertThrows(IllegalArgumentException.class, () -> download(args().put("entryIndex", 0)));
        assertThrows(IllegalArgumentException.class, () -> download(args().put("offset", -1)));
        assertThrows(IllegalArgumentException.class, () -> download(args().put("offset", 7)));
        assertThrows(IllegalArgumentException.class, () -> download(args().put("offset", "2147483648")));
        assertThrows(IllegalArgumentException.class, () -> download(args().put("limit", 0)));
        assertThrows(IllegalArgumentException.class, () -> download(args().put("limit", CHUNK_SIZE + 1)));
        assertThrows(IllegalArgumentException.class, () -> download(args().put("limit", 1.5)));
        assertThrows(IllegalArgumentException.class, () -> download(json.createObjectNode().put("attachmentId", 5)));
    }

    @Test
    void computesLegacyDigestAndRejectsAReplacementBetweenReads() {
        byte[] original = "旧版".getBytes(UTF_8);
        store("原件.txt", original).setFileSha256(null);
        var first = download(args().put("limit", 2));
        assertEquals(sha256(original), first.path("fileSha256").asText());
        var next = args().put("offset", 2).put("expectedFileSha256", first.path("fileSha256").asText());
        var replacement = store("原件.txt", "新版".getBytes(UTF_8));
        assertThrows(IllegalArgumentException.class, () -> download(next));
        assertThrows(IllegalArgumentException.class, () -> read(next));
        replacement.setFileSha256(sha256(original));
        assertThrows(IllegalStateException.class, () -> download(args()));
    }

    private void assertDownload(ObjectNode request, byte[] archive, byte[] expected) {
        var bytes = new ByteArrayOutputStream();
        String fileHash = sha256(archive);
        String hash = sha256(expected);
        for (int offset = 0; offset < expected.length; offset += CHUNK_SIZE) {
            var page = download(request.put("offset", offset).put("expectedFileSha256", fileHash));
            assertEquals("bytes", page.path("unit").asText());
            assertEquals("base64", page.path("encoding").asText());
            assertEquals(fileHash, page.path("fileSha256").asText());
            assertEquals(hash, page.path("sha256").asText());
            assertEquals(expected.length, page.path("total").asInt());
            bytes.writeBytes(Base64.getDecoder().decode(page.path("content").asText()));
            assertEquals(Math.min(expected.length, offset + CHUNK_SIZE), bytes.size());
            assertEquals(bytes.size(), page.path("nextOffset").asInt());
            assertEquals(bytes.size() == expected.length, page.path("complete").asBoolean());
        }
        assertArrayEquals(expected, bytes.toByteArray());
    }

    private ObjectNode args() {
        return json.createObjectNode().put("attachmentId", 5).put("intakeId", 9);
    }

    private ObjectNode read(ObjectNode request) {
        return reader.read(request, false, null).fields();
    }

    private ObjectNode download(ObjectNode request) {
        return reader.read(request, true, external).fields();
    }

    private AttachmentEntity store(String name, byte[] content) {
        var entity = new AttachmentEntity();
        entity.setId(5L);
        entity.setBizId(9L);
        entity.setBizType(AttachmentService.INTAKE_ATTACHMENT);
        entity.setFileName(name);
        entity.setFileContent(content);
        entity.setFileSize((long) content.length);
        entity.setFileSha256(sha256(content));
        when(attachments.findByIdWithContent(5L)).thenReturn(entity);
        return entity;
    }

    private byte[] archive(byte[] binary) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes); var doc = new XWPFDocument()) {
            zip.putNextEntry(new ZipEntry("材料/"));
            zip.putNextEntry(new ZipEntry("材料/说明.docx"));
            doc.createParagraph().createRun().setText("正文".repeat(4100) + "末尾");
            var docBytes = new ByteArrayOutputStream();
            doc.write(docBytes);
            docBytes.writeTo(zip);
            zip.putNextEntry(new ZipEntry("材料/页面.html"));
            zip.write("<meta charset=utf-8><script>hidden()</script><p>可见内容</p>".getBytes(UTF_8));
            zip.putNextEntry(new ZipEntry("材料/图片.png"));
            zip.write(IMAGE);
            zip.putNextEntry(new ZipEntry("材料/数据.bin"));
            zip.write(binary);
        }
        return bytes.toByteArray();
    }
}
