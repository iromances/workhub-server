package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundMapper;
import cn.aslight.workhub.dao.test.TestRoundSeqMapper;
import cn.aslight.workhub.model.attachment.AttachmentResponse;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseResponse;
import cn.aslight.workhub.model.test.TestCaseStep;
import cn.aslight.workhub.model.test.TestRoundCaseEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-15：建轮次、加用例、记结果、传截图、关闭出报告。 */
class TestRoundServiceTest {
    private static final String P = TestRoundCaseEntity.PASS;
    private static final String F = TestRoundCaseEntity.FAIL;
    private static final String N = TestRoundCaseEntity.PENDING;
    private static final String PERIOD = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));

    private final TestRoundMapper rounds = mock(TestRoundMapper.class);
    private final TestRoundCaseMapper roundCases = mock(TestRoundCaseMapper.class);
    private final TestRoundSeqMapper seq = mock(TestRoundSeqMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final TestCaseMapper cases = mock(TestCaseMapper.class);
    private final TestCaseService caseService = mock(TestCaseService.class);
    private final AttachmentService attachments = mock(AttachmentService.class);
    private final IterationTicketMapper ticketMapper = mock(IterationTicketMapper.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final ObjectMapper json = JsonMapper.builder().addModule(new JavaTimeModule()).build();
    private final TestRoundService service = new TestRoundService(rounds, roundCases, seq, intakes, cases, caseService,
            attachments, ticketMapper, permissions, json);

    @Test
    void roundsCanBeCreatedOnlyAfterDevelopmentIsDoneAndAreNumberedPerIntake() {
        when(intakes.findById(303L)).thenReturn(intake("开发中"));
        IllegalArgumentException early = assertThrows(IllegalArgumentException.class,
                () -> service.create(new TestRoundModels.CreateRequest(303L, "冒烟", "SMOKE", null, null), "tester"));
        assertTrue(early.getMessage().contains("开发完成"));

        when(intakes.findById(303L)).thenReturn(intake("测试中"));
        IllegalArgumentException type = assertThrows(IllegalArgumentException.class,
                () -> service.create(new TestRoundModels.CreateRequest(303L, "冒烟", "UAT", null, null), "tester"));
        assertTrue(type.getMessage().contains("冒烟、功能或回归"));

        when(rounds.findMaxSeqNo(303L)).thenReturn(2);
        when(seq.lockSeq(PERIOD)).thenReturn(7);
        doAnswer(invocation -> {
            ((TestRoundEntity) invocation.getArgument(0)).setId(5L);
            return 1;
        }).when(rounds).insert(any(TestRoundEntity.class));
        when(rounds.findTicketsOfRound(5L)).thenReturn(List.of());

        TestRoundModels.Summary created = service.create(
                new TestRoundModels.CreateRequest(303L, " 第一轮 ", "smoke", " test ", true), "tester");

        assertEquals("TR" + PERIOD + "0008", created.roundNo(), "本月第 8 轮");
        assertEquals(Integer.valueOf(3), created.seqNo(), "这个需求的第 3 轮");
        assertEquals("SMOKE", created.roundType(), "类型大小写不敏感");
        assertEquals("TEST", created.environmentCode(), "环境转大写以外的空白去掉");
        assertTrue(created.autoExecuteEnabled(), "建轮次时勾了才开");
        assertEquals("tester", created.createdBy());
        verify(seq).updateSeq(PERIOD, 8);
    }

    @Test
    void autoExecuteStaysOffUnlessItIsCheckedWhenTheRoundIsCreated() {
        when(intakes.findById(303L)).thenReturn(intake("待验收"));
        when(rounds.findMaxSeqNo(303L)).thenReturn(0);
        when(seq.lockSeq(PERIOD)).thenReturn(null);
        when(rounds.findTicketsOfRound(anyLong())).thenReturn(List.of());

        TestRoundModels.Summary created = service.create(
                new TestRoundModels.CreateRequest(303L, "功能轮", "FUNCTION", null, null), "tester");

        assertFalse(created.autoExecuteEnabled(), "不勾就是关");
        assertEquals("TR" + PERIOD + "0001", created.roundNo());
        assertNull(created.environmentCode());
        assertEquals(0, created.counts().total());
    }

    @Test
    void addCasesRejectsDeprecatedMissingAndRepeatedCasesAndOnlyRegressionBringsPreviousFailures() {
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, TestRoundEntity.FUNCTION, 2));
        IllegalArgumentException notRegression = assertThrows(IllegalArgumentException.class,
                () -> service.addCases(5L, new TestRoundModels.CaseAddRequest(null, true), "tester"));
        assertTrue(notRegression.getMessage().contains("只有回归轮"));

        when(cases.findByIds(List.of(11L, 12L, 13L))).thenReturn(List.of(
                aCase(11L, TestCaseEntity.REVIEWED), aCase(12L, TestCaseEntity.DEPRECATED), aCase(13L, TestCaseEntity.REVIEWED)));
        IllegalArgumentException deprecated = assertThrows(IllegalArgumentException.class,
                () -> service.addCases(5L, new TestRoundModels.CaseAddRequest(List.of(11L, 12L, 13L), false), "tester"));
        assertTrue(deprecated.getMessage().contains("已废弃"));

        when(roundCases.find(5L, 11L)).thenReturn(new TestRoundCaseEntity());
        when(cases.findByIds(List.of(11L, 13L))).thenReturn(List.of(aCase(11L, TestCaseEntity.REVIEWED), aCase(13L, TestCaseEntity.REVIEWED)));
        IllegalArgumentException repeated = assertThrows(IllegalArgumentException.class,
                () -> service.addCases(5L, new TestRoundModels.CaseAddRequest(List.of(11L, 13L), false), "tester"));
        assertTrue(repeated.getMessage().contains("已经在这一轮里"));

        when(cases.findByIds(List.of(13L, 99L))).thenReturn(List.of(aCase(13L, TestCaseEntity.REVIEWED)));
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> service.addCases(5L, new TestRoundModels.CaseAddRequest(List.of(13L, 99L), false), "tester"));
        assertTrue(missing.getMessage().contains("用例不存在：99"));

        assertEquals(0, service.addCases(5L, new TestRoundModels.CaseAddRequest(null, false), "tester"), "没有要加的就什么都不做");
        verify(roundCases, never()).insert(any(TestRoundCaseEntity.class));

        // 回归轮：点选的在前，带入上一轮没通过的在后；上一轮已经通过的不带
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, TestRoundEntity.REGRESSION, 3));
        when(roundCases.findCaseIdsNotPassed(303L, 2)).thenReturn(List.of(21L, 22L));
        when(cases.findByIds(List.of(13L, 21L, 22L))).thenReturn(List.of(
                aCase(13L, TestCaseEntity.REVIEWED), aCase(21L, TestCaseEntity.REVIEWED), aCase(22L, TestCaseEntity.REVIEWED)));

        int added = service.addCases(5L, new TestRoundModels.CaseAddRequest(List.of(13L), true), "tester");

        assertEquals(3, added);
        ArgumentCaptor<TestRoundCaseEntity> inserted = ArgumentCaptor.forClass(TestRoundCaseEntity.class);
        verify(roundCases, times(3)).insert(inserted.capture());
        assertEquals(List.of(13L, 21L, 22L), inserted.getAllValues().stream().map(TestRoundCaseEntity::getCaseId).toList());
        assertTrue(inserted.getAllValues().stream().allMatch(row -> row.getRoundId().equals(5L) && row.getIntakeId().equals(303L)));
    }

    @Test
    void closingARoundRejectsMoreChangesAndSetResultNotesWhenAHumanOverridesTheAgent() {
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.CLOSED, TestRoundEntity.FUNCTION, 1));
        IllegalArgumentException closed = assertThrows(IllegalArgumentException.class,
                () -> service.setResult(5L, 77L, new TestRoundModels.ResultRequest(P, null, 4L), "tester"));
        assertTrue(closed.getMessage().contains("已关闭"));

        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, TestRoundEntity.FUNCTION, 1));
        TestRoundCaseEntity row = row(77L, 11L, F);
        row.setResultSource(TestRoundCaseEntity.AGENT);
        row.setAiReason("页面报 500");
        row.setVersion(4L);
        when(roundCases.findById(77L)).thenReturn(row);
        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class,
                () -> service.setResult(5L, 77L, new TestRoundModels.ResultRequest("MAYBE", null, 4L), "tester"));
        assertTrue(unknown.getMessage().contains("结果只能是"));

        when(cases.findById(11L)).thenReturn(aCase(11L, TestCaseEntity.REVIEWED));
        when(caseService.toResponse(any(TestCaseEntity.class))).thenReturn(item(11L, "TC2026120011", "登录"));
        when(attachments.listTestRoundEvidence(77L)).thenReturn(List.of());
        when(roundCases.updateResult(eq(77L), eq(P), contains("【人工由「失败」改为「通过」】"), eq("tester"), eq(4L)))
                .thenAnswer(invocation -> {
                    // 落库后这一行的状态：结果变成通过，来源变成人工
                    row.setResult(P);
                    row.setResultSource(TestRoundCaseEntity.HUMAN);
                    return 1;
                });

        TestRoundModels.RoundCase updated = service.setResult(5L, 77L, new TestRoundModels.ResultRequest("pass", "重试后正常", 4L), "tester");

        assertEquals(P, updated.result());
        assertEquals("TC2026120011", updated.caseNo());

        when(roundCases.updateResult(eq(77L), eq(F), any(), eq("tester"), eq(9L))).thenReturn(0);
        IllegalArgumentException stale = assertThrows(IllegalArgumentException.class,
                () -> service.setResult(5L, 77L, new TestRoundModels.ResultRequest(F, "又坏了", 9L), "tester"));
        assertTrue(stale.getMessage().contains("刷新后重试"));
    }

    @Test
    void evidenceMustBeAnImageWithinTheSizeAndCountLimits() {
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, TestRoundEntity.FUNCTION, 1));
        when(roundCases.findById(77L)).thenReturn(row(77L, 11L, F));

        IllegalArgumentException empty = assertThrows(IllegalArgumentException.class,
                () -> service.uploadEvidence(5L, 77L, new MockMultipartFile("file", new byte[0]), "tester"));
        assertTrue(empty.getMessage().contains("请选择截图"));
        IllegalArgumentException notImage = assertThrows(IllegalArgumentException.class,
                () -> service.uploadEvidence(5L, 77L, new MockMultipartFile("file", "a.txt", "text/plain", new byte[]{1}), "tester"));
        assertTrue(notImage.getMessage().contains("只支持图片"));
        IllegalArgumentException tooBig = assertThrows(IllegalArgumentException.class,
                () -> service.uploadEvidence(5L, 77L, new MockMultipartFile("file", "a.png", "image/png", new byte[20 * 1024 * 1024 + 1]), "tester"));
        assertTrue(tooBig.getMessage().contains("20MB"));

        AttachmentResponse existing = mock(AttachmentResponse.class);
        when(attachments.listTestRoundEvidence(77L)).thenReturn(List.copyOf(java.util.Collections.nCopies(6, existing)));
        IllegalArgumentException full = assertThrows(IllegalArgumentException.class,
                () -> service.uploadEvidence(5L, 77L, new MockMultipartFile("file", "a.png", "image/png", new byte[]{1}), "tester"));
        assertTrue(full.getMessage().contains("最多 6 张"));

        when(attachments.listTestRoundEvidence(77L)).thenReturn(List.of());
        when(attachments.appendTestRoundEvidence(eq(77L), any())).thenReturn(List.of(existing));
        assertEquals(1, service.uploadEvidence(5L, 77L, new MockMultipartFile("file", "a.png", "image/png", new byte[]{1}), "tester").size());
    }

    @Test
    void closeRefusesWhileTheAgentIsRunningAndOtherwiseStoresTheReport() {
        TestRoundEntity executing = round(TestRoundEntity.OPEN, TestRoundEntity.FUNCTION, 1);
        executing.setExecuteStatus(TestRoundEntity.EXEC_RUNNING);
        when(rounds.findById(5L)).thenReturn(executing);
        IllegalArgumentException busy = assertThrows(IllegalArgumentException.class, () -> service.close(5L, "tester"));
        assertTrue(busy.getMessage().contains("等它结束"));
        verify(rounds, never()).close(anyLong(), anyString(), anyString(), anyLong());

        TestRoundEntity open = round(TestRoundEntity.OPEN, TestRoundEntity.FUNCTION, 1);
        open.setVersion(3L);
        when(intakes.findById(303L)).thenReturn(intake("测试中"));
        when(rounds.findById(5L)).thenReturn(open);
        TestRoundCaseEntity failed = row(78L, 12L, F);
        failed.setRemark("库存没扣");
        when(roundCases.findByRoundId(5L)).thenReturn(List.of(row(77L, 11L, P), failed, row(79L, 13L, N)));
        when(cases.findById(11L)).thenReturn(aCase(11L, TestCaseEntity.REVIEWED));
        when(cases.findById(12L)).thenReturn(aCase(12L, TestCaseEntity.REVIEWED));
        when(cases.findById(13L)).thenReturn(aCase(13L, TestCaseEntity.REVIEWED));
        when(cases.findByIds(List.of(11L, 12L, 13L))).thenReturn(List.of(
                aCase(11L, TestCaseEntity.REVIEWED), aCase(12L, TestCaseEntity.REVIEWED), aCase(13L, TestCaseEntity.REVIEWED)));
        when(caseService.toResponse(any(TestCaseEntity.class))).thenReturn(item(11L, "TC2026120011", "登录"));
        when(attachments.mapTestRoundEvidence(anyList())).thenReturn(Map.of());
        when(rounds.findTicketsOfRound(5L)).thenReturn(List.of(ticket(9L, "TK-9", "P1", "OPEN")));
        when(rounds.close(eq(5L), anyString(), eq("tester"), eq(3L))).thenReturn(1);

        service.close(5L, "tester");

        ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
        verify(rounds).close(eq(5L), stored.capture(), eq("tester"), eq(3L));
        TestRoundModels.Report report = assertDoesNotThrow(() -> json.readValue(stored.getValue(), TestRoundModels.Report.class));
        assertEquals(3, report.total(), "没出结果的也进报告");
        assertEquals(1, report.fail());
        assertEquals(1, report.notRun());
        assertEquals("TC2026120012", report.failures().get(0).caseNo());
        assertEquals("库存没扣", report.failures().get(0).remark());
        assertEquals(1, report.tickets().total());

        when(rounds.close(anyLong(), anyString(), anyString(), anyLong())).thenReturn(0);
        IllegalArgumentException stale = assertThrows(IllegalArgumentException.class, () -> service.close(5L, "tester"));
        assertTrue(stale.getMessage().contains("刷新后重试"));
    }

    private static TestRoundEntity round(String status, String type, int seqNo) {
        TestRoundEntity round = new TestRoundEntity();
        round.setId(5L);
        round.setRoundNo("TR" + PERIOD + "0001");
        round.setIntakeId(303L);
        round.setSeqNo(seqNo);
        round.setTitle("第一轮");
        round.setRoundType(type);
        round.setEnvironmentCode("TEST");
        round.setStatus(status);
        round.setVersion(3L);
        return round;
    }

    private static TestRoundCaseEntity row(Long id, Long caseId, String result) {
        TestRoundCaseEntity row = new TestRoundCaseEntity();
        row.setId(id);
        row.setRoundId(5L);
        row.setCaseId(caseId);
        row.setIntakeId(303L);
        row.setResult(result);
        row.setVersion(0L);
        return row;
    }

    private static TestCaseEntity aCase(Long id, String status) {
        TestCaseEntity entity = new TestCaseEntity();
        entity.setId(id);
        entity.setCaseNo("TC20261200" + id);
        entity.setTitle("用例" + id);
        entity.setStatus(status);
        return entity;
    }

    private static TestCaseResponse item(Long id, String caseNo, String title) {
        return new TestCaseResponse(id, caseNo, "BL000001", "saps", 0L, "订单/下单", title, "已登录",
                List.of(new TestCaseStep(1, "点登录", "进入首页")), "进入首页", null, "P1", "FUNCTION", "REVIEWED", "MANUAL",
                null, "tester", List.of(), 0L, "tester", null, null, null);
    }

    private static IntakeRecordEntity intake(String demandStatus) {
        IntakeRecordEntity intake = new IntakeRecordEntity();
        intake.setId(303L);
        intake.setBusinessLineCode("BL000001");
        intake.setRequirementName("保费分期登录改造");
        intake.setDemandStatus(demandStatus);
        return intake;
    }

    private static TestRoundModels.TicketRef ticket(Long id, String no, String severity, String status) {
        TestRoundModels.TicketRef ticket = new TestRoundModels.TicketRef();
        ticket.setId(id);
        ticket.setTicketNo(no);
        ticket.setSeverity(severity);
        ticket.setStatus(status);
        return ticket;
    }
}
