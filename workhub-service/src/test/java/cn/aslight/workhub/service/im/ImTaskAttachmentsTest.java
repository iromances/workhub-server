package cn.aslight.workhub.service.im;

import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.service.agent.AgentWorkspaceService;
import cn.aslight.workhub.service.im.ImAgentClient.ImAttachment;
import cn.aslight.workhub.service.im.ImTaskAttachments.AttachmentException;
import cn.aslight.workhub.service.im.ImTaskPromptBuilder.Attachment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-09：IM 任务触发消息的附件。下载到员工工作区的 im/&lt;任务号&gt;/、核对平台给的校验值、
 * 文本类的内容取出来、任务结束后清理。平台用本地的假服务（{@link ImFakePlatform}），工作区是临时目录。
 */
class ImTaskAttachmentsTest {
    private static final String CONTENT = "需求说明：青松 12 月 30 日上线";

    private ImServiceFixture f;
    private ImFakePlatform platform;
    private Path workspace;
    private AgentDefinitionEntity agent;
    private ImTaskAttachments attachments;

    @BeforeEach
    void setUp() throws IOException {
        f = ImServiceFixture.start();
        platform = f.platform;
        workspace = Files.createTempDirectory("wh-im-attachments-");
        AgentWorkspaceService workspaces = mock(AgentWorkspaceService.class);
        when(workspaces.ensureWorkspace(anyString())).thenAnswer(call -> Files.createDirectories(workspace.resolve(call.<String>getArgument(0))));
        attachments = new ImTaskAttachments(f.client, workspaces);
        agent = f.agentStore.get(f.agent("周报助手", "shihao", true, "说明"));
    }

    @AfterEach
    void tearDown() throws Exception {
        f.close();
        try (Stream<Path> walk = Files.walk(workspace)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    @Test
    void attachmentsAreDownloadedIntoTheTaskDirectoryCheckedAndListedWithPathAndChecksum() throws IOException {
        platform.json("GET", "/agent/v1/files/f_1", CONTENT);

        List<Attachment> stored = attachments.download(agent, "tsk_1", List.of(
                new ImAttachment("f_1", "需求说明.txt", (long) CONTENT.getBytes(StandardCharsets.UTF_8).length, sha(CONTENT), "text/plain")), f.access());

        assertEquals(1, stored.size());
        Attachment file = stored.getFirst();
        Path expected = workspace.resolve(agent.id()).resolve("im").resolve("tsk_1").resolve("需求说明.txt");
        assertEquals(expected.toString(), file.path(), "在该员工工作区的 im/<任务号>/ 下");
        assertEquals(CONTENT, Files.readString(expected), "内容原样落盘");
        assertEquals(sha(CONTENT), file.sha256(), "列出的是算出来的校验值");
        assertEquals(CONTENT, file.text(), "文本类附件的内容取出来给输入用");
        assertEquals("text/plain", file.mimeType());
        assertEquals("Bearer " + ImServiceFixture.TOKEN, platform.last("GET", "/agent/v1/files/f_1").header("Authorization"));
    }

    @Test
    void theTaskIdAndFileNamesCannotEscapeTheTaskDirectoryAndDuplicatesDoNotOverwrite() throws IOException {
        platform.json("GET", "/agent/v1/files/f_1", "一");
        platform.json("GET", "/agent/v1/files/f_2", "二");
        String taskDirectory = "../../elsewhere".replaceAll("[^A-Za-z0-9_-]", "_");

        List<Attachment> stored = attachments.download(agent, "../../elsewhere", List.of(
                new ImAttachment("f_1", "../../屏幕截图 1.png.txt", 3L, sha("一"), null),
                new ImAttachment("f_2", "屏幕截图 1.png.txt", 3L, sha("二"), null)), f.access());

        Path directory = workspace.resolve(agent.id()).resolve("im").resolve(taskDirectory);
        assertTrue(Files.isDirectory(directory), "任务号里的斜杠和点都换掉，目录仍在 im/ 下：" + directory);
        // 重名的在扩展名前加序号，不覆盖先下载的
        assertEquals(List.of("屏幕截图 1.png.txt", "屏幕截图 1.png (2).txt"),
                stored.stream().map(Attachment::fileName).toList());
        assertEquals("一", Files.readString(directory.resolve("屏幕截图 1.png.txt")));
        assertEquals("二", Files.readString(directory.resolve("屏幕截图 1.png (2).txt")));
        assertFalse(Files.exists(workspace.resolve("elsewhere")), "没有写到工作区外面");
        assertFalse(Files.exists(workspace.getParent().resolve("elsewhere")));
    }

    @Test
    void aChecksumThatDoesNotMatchAnIncompleteDownloadOrAnUnreadableChecksumFailsTheTask() {
        platform.json("GET", "/agent/v1/files/f_1", CONTENT);

        AttachmentException mismatch = assertThrows(AttachmentException.class, () -> attachments.download(agent, "t", List.of(
                new ImAttachment("f_1", "说明.txt", null, "0".repeat(64), "text/plain")), f.access()));
        assertTrue(mismatch.getMessage().startsWith("说明.txt 下载后与平台给的校验值对不上"), mismatch.getMessage());

        AttachmentException incomplete = assertThrows(AttachmentException.class, () -> attachments.download(agent, "t", List.of(
                new ImAttachment("f_1", "说明.txt", 99L, null, "text/plain")), f.access()));
        assertTrue(incomplete.getMessage().contains("没有下载完整"), incomplete.getMessage());

        AttachmentException unreadable = assertThrows(AttachmentException.class, () -> attachments.download(agent, "t", List.of(
                new ImAttachment("f_1", "说明.txt", null, "不是校验值", "text/plain")), f.access()));
        assertTrue(unreadable.getMessage().contains("不是认得的写法"), unreadable.getMessage());

        AttachmentException noId = assertThrows(AttachmentException.class, () -> attachments.download(agent, "t", List.of(
                new ImAttachment(null, "说明.txt", null, null, "text/plain")), f.access()));
        assertTrue(noId.getMessage().contains("没有文件编号"), noId.getMessage());
    }

    @Test
    void bothHexAndBase64ChecksumsAreAcceptedIgnoringCaseAndPrefix() {
        byte[] bytes = CONTENT.getBytes(StandardCharsets.UTF_8);
        String hex = sha(CONTENT);
        String base64 = Base64.getEncoder().encodeToString(HexFormat.of().parseHex(hex));

        assertNull(ImTaskAttachments.checksumProblem(hex, bytes));
        assertNull(ImTaskAttachments.checksumProblem("SHA256:" + hex.toUpperCase(), bytes));
        assertNull(ImTaskAttachments.checksumProblem(" " + base64 + " ", bytes));
        assertNull(ImTaskAttachments.checksumProblem(Base64.getUrlEncoder().encodeToString(HexFormat.of().parseHex(hex)), bytes));
        assertNotNullProblem(ImTaskAttachments.checksumProblem("f".repeat(64), bytes));
        assertNotNullProblem(ImTaskAttachments.checksumProblem(hex.substring(1) + "0", bytes));
    }

    @Test
    void whenThePlatformCannotServeTheFileTheFailureIsLeftToTheCallerToRetry() {
        platform.route("GET", "/agent/v1/files/f_gone",
                recorded -> ImFakePlatform.Reply.json(404, "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"gone\"}}"));

        ImAgentClientException failure = assertThrows(ImAgentClientException.class, () -> attachments.download(agent, "t", List.of(
                new ImAttachment("f_gone", "说明.txt", null, null, "text/plain")), f.access()));

        assertEquals(ImAgentClientException.Category.REMOTE_ERROR, failure.category());
    }

    @Test
    void textIsReadFromUtf8AndGbkFilesButNotFromBinaryOnes() throws Exception {
        assertEquals("abc", ImTaskAttachments.textContent("a.txt", "text/plain; charset=utf-8", "abc".getBytes(StandardCharsets.UTF_8)));
        assertEquals("abc", ImTaskAttachments.textContent("a.txt", null,
                concat(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, "abc".getBytes(StandardCharsets.UTF_8))), "UTF-8 的 BOM 去掉");
        assertEquals("ab", ImTaskAttachments.textContent("a.txt", null,
                concat(new byte[]{(byte) 0xFF, (byte) 0xFE}, "ab".getBytes(StandardCharsets.UTF_16LE))), "UTF-16 带 BOM");
        String exported = "姓名,金额\n张三,12";
        assertEquals(exported, ImTaskAttachments.textContent("名单.csv", "text/csv", exported.getBytes(Charset.forName("GB18030"))),
                "Windows 上导出的 CSV 常是 GBK：声明是文本时按 GB18030 再试一次");
        assertEquals("", ImTaskAttachments.textContent("a.txt", "text/plain", new byte[0]), "空文件是空文本");
        assertEquals("字".repeat(ImTaskPromptBuilder.ATTACHMENT_CHARS),
                ImTaskAttachments.textContent("a.log", null, "字".repeat(20_000).getBytes(StandardCharsets.UTF_8)), "每个文件的内容截到上限");

        assertNull(ImTaskAttachments.textContent("名单.bin", "application/octet-stream", exported.getBytes(Charset.forName("GB18030"))),
                "类型写明是二进制的不试");
        assertNull(ImTaskAttachments.textContent("图.png", "image/png", "<svg/>".getBytes(StandardCharsets.UTF_8)), "图片即使内容是文本也不读");
        assertNull(ImTaskAttachments.textContent("a.zip", null, new byte[]{0x50, 0x4B, 0x03, 0x04, 0x00, 0x00}), "带 NUL 的按二进制处理");
        assertNull(ImTaskAttachments.textContent("a", null, exported.getBytes(Charset.forName("GB18030"))),
                "没有说是文本、又不是 UTF-8 的，不当文本");
        assertNull(ImTaskAttachments.textContent("报表.pdf", "application/pdf", "%PDF-1.7".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void cleanupRemovesOnlyThatTasksDirectoryAndToleratesAMissingOne() throws IOException {
        platform.json("GET", "/agent/v1/files/f_1", CONTENT);
        attachments.download(agent, "tsk_1", List.of(new ImAttachment("f_1", "说明.txt", null, null, "text/plain")), f.access());
        attachments.download(agent, "tsk_2", List.of(new ImAttachment("f_1", "说明.txt", null, null, "text/plain")), f.access());
        Path im = workspace.resolve(agent.id()).resolve("im");

        attachments.cleanup(agent.id(), "tsk_1");

        assertFalse(Files.exists(im.resolve("tsk_1")), "这个任务的附件清掉了");
        assertTrue(Files.exists(im.resolve("tsk_2").resolve("说明.txt")), "别的任务的不受影响");
        attachments.cleanup(agent.id(), "tsk_2");
        assertFalse(Files.exists(im), "im/ 空了也一并删掉");
        attachments.cleanup(agent.id(), "tsk_9");
        assertTrue(Files.isDirectory(workspace.resolve(agent.id())), "员工工作区本身留着");
    }

    private static void assertNotNullProblem(String problem) {
        assertTrue(problem != null && problem.contains("对不上"), problem);
    }

    private static byte[] concat(byte[] head, byte[] tail) {
        byte[] bytes = Arrays.copyOf(head, head.length + tail.length);
        System.arraycopy(tail, 0, bytes, head.length, tail.length);
        return bytes;
    }

    private static String sha(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
