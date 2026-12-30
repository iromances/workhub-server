package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.TestCaseDraft;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestGenerationModels;
import cn.aslight.workhub.model.test.TestGenerationModels.ImportCase;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.test.TestHubClient.RawCase;
import cn.aslight.workhub.service.test.TestHubClient.RawStep;
import cn.aslight.workhub.service.test.TestHubClient.Session;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-23：TestHub 桥接导入——预览不写库、按来源编号去重、映射口径、凭据不外露。 */
class TestHubImportServiceTest {
    private final TestCaseService caseService = mock(TestCaseService.class);
    private final TestCaseMapper caseMapper = mock(TestCaseMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final TestHubClient client = mock(TestHubClient.class);
    private final TestHubImportService service = new TestHubImportService(client, caseService, caseMapper, intakes, permissions);

    @Test
    void previewOnlyReadsAndMapsWithoutTouchingTheCaseLibrary() {
        URI base = URI.create("http://testhub:8000/");
        when(client.login(eq(base), eq("admin"), eq("secret"))).thenReturn(new Session("access-1", "refresh-1"));
        when(client.generatedCases(base, "access-1", "")).thenReturn(List.of(raw(1L, "紧急", "功能"), raw(2L, "中", "接口")));

        TestGenerationModels.ImportResult result = service.importCases(
                request("http://testhub:8000/", "", "BL000001", true), "tester");

        assertTrue(result.preview());
        assertEquals(2, result.total());
        assertEquals(0, result.imported());
        ImportCase first = result.sample().get(0);
        assertEquals("testhub:generated-case:1", first.origin());
        assertEquals("P0", first.priority(), "紧急对应 P0");
        assertEquals("FUNCTION", first.caseType(), "功能对应功能");
        assertEquals(2, first.steps().size());
        assertEquals("P2", result.sample().get(1).priority(), "中对应 P2");
        assertEquals("API", result.sample().get(1).caseType());
        verify(client).logout(base, "refresh-1");
        verifyNoInteractions(caseService, caseMapper);
    }

    @Test
    void importingSkipsWhatWasImportedBeforeAndListsWhatCannotBeUsed() {
        URI base = URI.create("http://testhub:8000/");
        when(client.login(eq(base), anyString(), anyString())).thenReturn(new Session("access-1", "refresh-1"));
        when(client.generatedCases(base, "access-1", "7")).thenReturn(List.of(
                raw(1L, "高", "功能"), raw(2L, "低", "界面"), raw(3L, null, null), raw(4L, "高", "功能")));
        when(caseMapper.findOrigins(List.of(
                "testhub:generated-case:1", "testhub:generated-case:2", "testhub:generated-case:3", "testhub:generated-case:4")))
                .thenReturn(List.of("testhub:generated-case:2"));
        when(intakes.findById(303L)).thenReturn(new IntakeRecordEntity());
        // 第 3 条没有步骤：不落库
        when(caseService.createDraft(any(TestCaseDraft.class), eq("tester"))).thenAnswer(invocation -> {
            TestCaseDraft draft = invocation.getArgument(0);
            TestCaseEntity entity = new TestCaseEntity();
            entity.setId("testhub:generated-case:1".equals(draft.origin()) ? 501L : 502L);
            return entity;
        });

        TestGenerationModels.ImportResult result = service.importCases(
                new TestGenerationModels.TestHubImportRequest("http://testhub:8000/", "admin", "secret", "7", "BL000001",
                        "saps", 31L, 303L, false), "tester");

        assertEquals(4, result.total());
        assertEquals(2, result.imported());
        assertEquals(1, result.skipped(), "以前导过的按来源编号跳过");
        assertEquals(1, result.failed());
        assertEquals("没有操作步骤", result.failures().get(0).reason());
        assertTrue(result.sample().isEmpty(), "真导入不回样例");
        verify(caseService).requireOwner("BL000001", "saps", 31L);
        ArgumentCaptor<TestCaseDraft> drafts = ArgumentCaptor.forClass(TestCaseDraft.class);
        verify(caseService, times(2)).createDraft(drafts.capture(), eq("tester"));
        TestCaseDraft first = drafts.getAllValues().get(0);
        assertEquals(TestCaseEntity.DRAFT, first.status());
        assertEquals(TestCaseEntity.SOURCE_IMPORT, first.source());
        assertEquals("testhub:generated-case:1", first.origin());
        assertEquals("P1", first.priority(), "高对应 P1");
        verify(caseService).linkQuietly(501L, 303L, TestCaseEntity.LINK_NEW, "tester");
        verify(caseService).linkQuietly(502L, 303L, TestCaseEntity.LINK_NEW, "tester");
        verify(client).logout(eq(base), any());
    }

    @Test
    void badInputIsRejectedBeforeAnyRemoteCallAndErrorsNeverCarryThePassword() {
        verifyNoInteractions(client);
        IllegalArgumentException project = assertThrows(IllegalArgumentException.class, () -> service.importCases(
                request("http://testhub:8000/", "智能柜", "BL000001", true), "tester"));
        assertTrue(project.getMessage().contains("项目编号"));

        IllegalArgumentException url = assertThrows(IllegalArgumentException.class, () -> service.importCases(
                request("ftp://testhub/", "", "BL000001", true), "tester"));
        assertTrue(url.getMessage().contains("http"));

        IllegalArgumentException password = assertThrows(IllegalArgumentException.class, () -> service.importCases(
                new TestGenerationModels.TestHubImportRequest("http://testhub:8000/", "admin", "", "", "BL000001", null, null, null, true),
                "tester"), "密码不能为空");
        assertTrue(password.getMessage().contains("密码"));

        URI base = URI.create("http://testhub:8000/");
        when(client.login(eq(base), eq("admin"), eq("secret"))).thenThrow(new IllegalArgumentException("TestHub 登录失败，请检查地址、账号和密码"));
        IllegalArgumentException login = assertThrows(IllegalArgumentException.class, () -> service.importCases(
                request("http://testhub:8000/", "", "BL000001", true), "tester"));
        assertFalse(String.valueOf(login.getMessage()).contains("secret"), "报错里不能带密码");
        verifyNoInteractions(caseService, caseMapper);

        // 登录成功但读列表失败：也要登出，令牌不在 TestHub 那边挂着
        when(client.login(eq(base), eq("admin"), eq("secret"))).thenReturn(new Session("access-1", "refresh-1"));
        when(client.generatedCases(base, "access-1", "")).thenThrow(new IllegalArgumentException("连不上 TestHub，请检查地址和网络"));
        assertThrows(IllegalArgumentException.class, () -> service.importCases(request("http://testhub:8000/", "", "BL000001", true), "tester"));
        verify(client).logout(base, "refresh-1");
    }

    @Test
    void mappingKeepsTheStepStructureAndDropsWhatCannotBeRecognized() {
        ImportCase mapped = TestHubImportService.map(new RawCase(9L, "登录失败", "已开通",
                List.of(new RawStep(2, "点登录", "提示错误"), new RawStep(1, "输入错误密码", "没有反应")), "登录失败",
                "需要一个账号", "中", "接口"));
        assertEquals("testhub:generated-case:9", mapped.origin());
        assertEquals(2, mapped.steps().size());
        assertEquals("输入错误密码", mapped.steps().get(1).action(), "步骤原样保留，不重排也不丢");

        assertNull(TestHubImportService.map(null));
        assertEquals("没有标题", problem(" ", steps()));
        assertEquals("没有操作步骤", problem("标题", List.of()));
        assertEquals("第 1 步没有写操作内容", problem("标题", List.of(new TestGenerationModels.ImportStep(1, "  ", "看"))));
        assertEquals("第 1 步的操作内容超过 1000 字", problem("标题", List.of(new TestGenerationModels.ImportStep(1, "长".repeat(1001), "看"))));
        assertEquals("标题超过 300 字", problem("长".repeat(301), steps()));
        assertNull(problem("标题", steps()), "合规的没有问题");
    }

    private static List<TestGenerationModels.ImportStep> steps() {
        return List.of(new TestGenerationModels.ImportStep(1, "做", "看"));
    }

    private static String problem(String title, List<TestGenerationModels.ImportStep> steps) {
        return TestHubImportService.problemOf(new ImportCase("o", title, null, steps, null, null, "P1", "FUNCTION"));
    }

    private static RawCase raw(Long id, String priority, String type) {
        return new RawCase(id, "用例" + id, "前置", priority == null ? List.of()
                : List.of(new RawStep(1, "做第一步", "看到结果"), new RawStep(2, "做第二步", "看到结果二")),
                "最终结果", "测试数据", priority, type);
    }

    private static TestGenerationModels.TestHubImportRequest request(String baseUrl, String project, String businessLineCode, boolean preview) {
        return new TestGenerationModels.TestHubImportRequest(baseUrl, "admin", "secret", project, businessLineCode, null, null, null, preview);
    }
}
