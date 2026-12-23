package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.integration.wecom.WecomContactClient;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.model.intake.WecomApprovalSyncStateEntity;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-1a5980f6：一轮同步的完整行为。跑生产 Mapper SQL（H2），企微接口用内存版替身。 */
class WecomApprovalSyncServiceTest extends WecomApprovalSyncTestBase {
    private static final String GROUP = "wecom.approval";
    private static final long DAY = WecomApprovalSyncService.DAY;
    private static final long HOUR = 3600;
    private static final int MB = 1024 * 1024;
    private static final String LEGACY_DOWNLOAD_ERROR = "企微审批数据不可用或无权访问，请核对单据和应用权限";

    private final SysConfigService config = mock(SysConfigService.class);
    private final WecomApprovalClient client = mock(WecomApprovalClient.class);
    /** 内存版企微通讯录：没配置时是空的（客户端替身默认返回空列表）。 */
    private final WecomContactClient contactClient = mock(WecomContactClient.class);
    private final IntakeMapper intakeMapper = mock(IntakeMapper.class);
    private final IntakeService intake = mock(IntakeService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final SettableClock clock = new SettableClock();
    /** 内存版企微：模板 → 单号 → 详情。 */
    private final Map<String, Map<String, ObjectNode>> remote = new HashMap<>();
    private final List<String> detailCalls = new ArrayList<>();
    private final List<String> downloadCalls = new ArrayList<>();
    private final Set<String> unreadable = new HashSet<>();
    /** 下载会失败的素材标识。 */
    private final Set<String> undownloadable = new HashSet<>();
    private final Set<String> oversized = new HashSet<>();
    /** 各素材的文件内容与下载响应里的文件名；没配置的素材内容是「内容:素材标识」，响应不带文件名。 */
    private final Map<String, byte[]> bytes = new HashMap<>();
    private final Map<String, String> downloadNames = new HashMap<>();
    private int listCalls;
    private boolean listFails;
    private String lookback;
    private WecomApprovalSyncService service;

    @BeforeEach
    void setUp() {
        when(config.findPlainValue(GROUP, "enabled")).thenReturn("true");
        when(config.findPlainValue(GROUP, "developmentTemplateId")).thenReturn("dev");
        when(config.findPlainValue(GROUP, "operationsTemplateId")).thenReturn("ops");
        when(config.findPlainValue(GROUP, "user.applicant-101")).thenReturn("配置里的提出人");
        when(config.findPlainValue(GROUP, "syncLookbackDays")).thenAnswer(call -> lookback);
        when(config.requirePlainValue(GROUP, "corpId")).thenReturn(CORP);
        when(config.requireSecretValue(GROUP, "secret")).thenReturn("mock-only");
        stubWecom();
        var access = new WecomApprovalAccess(config, new WecomApprovalDirectory(contactClient, clock));
        service = new WecomApprovalSyncService(client, access, mapper,
                new WecomApprovalAttachments(new AttachmentService(attachmentMapper), mapper, access),
                config, intakeMapper, intake, transactions, json, clock, 0);
    }

    @Test
    void firstRunStoresRecentApprovalsApproversAndWalksHistoryOnce() {
        ObjectNode transferred = approval("dev", "101", NOW - DAY, 1, "u1", "u2");
        // 流程列表结构与 sp_record 相互镜像，另带抄送和办理节点，后两者不算审批人。
        ArrayNode nodes = transferred.putObject("process_list").putArray("node_list");
        nodes.addObject().put("node_type", 1).putArray("sub_node_list").addObject().put("userid", "u1").put("sp_yj", 1);
        nodes.addObject().put("node_type", 2).putArray("sub_node_list").addObject().put("userid", "cc").put("sp_yj", 1);
        nodes.addObject().put("node_type", 3).putArray("sub_node_list").addObject().put("userid", "handler").put("sp_yj", 1);
        remote("dev", transferred);
        ObjectNode named = approval("dev", "102", NOW - 2 * DAY, 2, "u1");
        ((ObjectNode) named.path("applyer")).put("name", "提出人102");
        remote("dev", named);
        remote("ops", approval("ops", "201", NOW - 3 * DAY, 2, "u2"));
        remote("dev", approval("dev", "301", NOW - 100 * DAY, 2, "u3"));

        var result = service.runScheduled();

        assertFalse(result.skipped());
        assertEquals(4, result.created());
        assertEquals(0, result.updated());
        assertEquals(0, result.failed());
        assertTrue(result.historyComplete(), "近 31 天之外的 301 也被历史回溯读到");
        assertEquals(4L, count("pm_intake_wecom_approval"));
        assertEquals(List.of("u1", "u2"), approversOf("101"), "抄送人、办理人不算审批人，同一人两处出现只留一行");
        assertEquals(List.of("u3"), approversOf("301"));
        WecomApprovalRecordEntity row = row("101");
        assertEquals("DEVELOPMENT", row.getTemplateType());
        assertEquals("dev", row.getTemplateId());
        assertEquals("研发需求", row.getTemplateName());
        assertEquals(NOW - DAY, row.getApplyTime());
        assertEquals(1, row.getStatus());
        assertEquals("配置里的提出人", row.getApplicantName());
        assertEquals("提出人102", row("102").getApplicantName());
        assertEquals("待核实", row("201").getApplicantName(), "没配映射、企微也没给名字时沿用待核实");
        assertEquals(WecomApproval.ContentStatus.SYNCED.code, row.getContentStatus(), "没有附件的单读一次就同步完");
        WecomApprovalSyncStateEntity state = mapper.findState(CORP);
        assertEquals("SUCCESS", state.getLastStatus());
        assertEquals(NOW, state.getLastStartedAt());
        assertEquals(NOW, state.getLastFinishedAt());
        assertNull(state.getLeaseOwner(), "收尾后释放租约");
        assertEquals(NOW - 365 * DAY, state.getHistorySince());
        assertTrue(state.getHistoryCoveredUntil() <= state.getHistorySince());
        assertEquals(1, Collections.frequency(detailCalls, "102"), "已在表里的单不重读详情");
        assertEquals(1, Collections.frequency(detailCalls, "101"), "刚发现的审批中的单，同一轮的状态跟进里不再重复读");

        int before = detailCalls.size();
        var second = service.runScheduled();
        assertEquals(0, second.created());
        assertEquals(0, second.updated());
        assertEquals(1, detailCalls.size() - before, "第二轮只重读审批中的那一张");
        assertEquals(4L, count("pm_intake_wecom_approval"));
    }

    @Test
    void refreshPicksUpTransferAndLaterStatusChange() {
        ObjectNode info = approval("dev", "111", NOW - DAY, 1, "boss");
        remote("dev", info);
        service.runScheduled();
        assertEquals(List.of("boss"), approversOf("111"));

        // boss 转审给 me：boss 的分支状态变 4（已转审），me 作为审批人出现在同一节点。
        info.set("sp_record", steps("boss", "4", "me", "1"));
        var afterTransfer = service.runScheduled();
        assertEquals(1, afterTransfer.updated());
        var approvers = approverRows("111");
        assertEquals(2, approvers.size());
        assertEquals("boss", approvers.get(0).get("USERID"));
        assertEquals(4, approvers.get(0).get("STEP_STATUS"));
        assertEquals("me", approvers.get(1).get("USERID"));
        assertEquals(1, approvers.get(1).get("STEP_STATUS"));
        assertEquals(1, approvers.get(1).get("NODE_INDEX"));

        info.put("sp_status", 2);
        int before = detailCalls.size();
        var approved = service.runScheduled();
        assertEquals(1, approved.updated());
        assertEquals(2, row("111").getStatus());
        assertEquals(1, detailCalls.size() - before, "库里还是审批中，本轮重读到已通过");
        service.runScheduled();
        assertEquals(1, detailCalls.size() - before, "已结束且刚读过的单本轮不再读");

        clock.advance(25 * 3600);
        var later = service.runScheduled();
        assertEquals(0, later.updated());
        assertEquals(2, detailCalls.size() - before, "满 24 小时后再读一次，内容没变只推进读取时间");
    }

    @Test
    void backfillKeepsPositionWhenTimeBudgetRunsOutAndResumesNextRun() {
        lookback = "120";
        remote("dev", approval("dev", "401", NOW - 40 * DAY, 2, "u1"));
        remote("dev", approval("dev", "402", NOW - 70 * DAY, 2, "u1"));
        remote("dev", approval("dev", "403", NOW - 110 * DAY, 2, "u1"));
        clock.stepSeconds = WecomApprovalSyncService.SCHEDULED_TIME_BUDGET / 3;

        var first = service.runScheduled();
        assertEquals(0, first.created());
        assertFalse(first.historyComplete());
        assertTrue(first.message().contains("本轮时间用完"), first.message());
        assertEquals(NOW, mapper.findState(CORP).getHistoryCoveredUntil(), "窗口没读完位置不动");
        assertEquals("SUCCESS", mapper.findState(CORP).getLastStatus());
        assertNull(mapper.findState(CORP).getLeaseOwner());

        clock.stepSeconds = 0;
        var second = service.runScheduled();
        assertEquals(3, second.created(), "下一轮把三个窗口读完，不重不漏");
        assertTrue(second.historyComplete());
        assertEquals(3L, count("pm_intake_wecom_approval"));
        assertEquals(1, Collections.frequency(detailCalls, "401"));
        assertEquals(1, Collections.frequency(detailCalls, "403"));
        assertTrue(mapper.findState(CORP).getHistoryCoveredUntil() <= NOW - 120 * DAY);
    }

    @Test
    void manualRunStopsAtCallBudgetAndNeverBackfills() {
        for (int i = 0; i < 130; i++) {
            remote("dev", approval("dev", String.format("6%03d", i), NOW - DAY - i * 60, 2, "u1"));
        }
        remote("dev", approval("dev", "902", NOW - 100 * DAY, 2, "u1"));

        var first = service.runManual("tester");

        assertFalse(first.skipped());
        assertEquals(WecomApprovalSyncService.MANUAL_CALL_BUDGET, first.created() + listCalls,
                "100 次调用预算用完即停：列表调用加详情调用正好 100 次");
        int createdFirst = first.created();
        assertTrue(first.message().contains("本轮调用次数用完"), first.message());
        assertFalse(first.historyComplete(), "手动同步不做历史回溯");
        assertEquals(NOW, mapper.findState(CORP).getHistoryCoveredUntil());
        assertNull(mapper.findApproval(CORP, "902"));

        var again = service.runManual("tester");
        assertTrue(again.skipped());
        assertTrue(again.message().contains("刚刚已同步过"), again.message());
        assertEquals(NOW, again.finishedAt());

        clock.advance(31);
        var resumed = service.runManual("tester");
        assertEquals(130 - createdFirst, resumed.created(), "预算外的单在下一轮补齐");
        assertNull(mapper.findApproval(CORP, "902"), "手动同步仍然不做历史回溯");

        var scheduled = service.runScheduled();
        assertEquals(1, scheduled.created());
        assertTrue(scheduled.historyComplete());
        assertEquals(131L, count("pm_intake_wecom_approval"));
    }

    @Test
    void skipsForAnyoneWhenAnotherInstanceHoldsTheLease() {
        remote("dev", approval("dev", "701", NOW - DAY, 2, "u1"));
        mapper.insertState(state(NOW - 365 * DAY, NOW));
        assertEquals(1, mapper.acquireLease(CORP, "other-instance", NOW + 90, NOW));

        var scheduled = service.runScheduled();
        assertTrue(scheduled.skipped());
        assertEquals("同步正在进行中，请稍后刷新列表", scheduled.message());
        var manual = service.runManual("tester");
        assertTrue(manual.skipped());
        assertFalse(manual.historyComplete());
        // REQ-47e72fa4 v1.1：手动同步不再按账号设限
        var stranger = service.runManual("stranger");
        assertTrue(stranger.skipped());
        assertEquals("同步正在进行中，请稍后刷新列表", stranger.message());
        assertTrue(detailCalls.isEmpty());
        verify(client, never()).list(any(), any(), any(), anyLong(), anyLong(), any(), anyInt());
        verify(client, never()).detail(any(), any(), any());
        verify(client, never()).download(any(), any(), any(), anyInt());
    }

    @Test
    void listFailureMarksRunErrorAndRethrowsForBothTriggers() {
        listFails = true;

        var scheduled = assertThrows(IllegalStateException.class, service::runScheduled);
        assertTrue(scheduled.getMessage().contains("企微应用凭据无效"));
        var manual = assertThrows(IllegalArgumentException.class, () -> service.runManual("tester"));
        assertTrue(manual.getMessage().contains("企微应用凭据无效"));
        WecomApprovalSyncStateEntity state = mapper.findState(CORP);
        assertEquals("ERROR", state.getLastStatus());
        assertTrue(state.getLastMessage().contains("企微应用凭据无效"), state.getLastMessage());
        assertEquals(NOW, state.getLastFinishedAt());
        assertNull(state.getLeaseOwner(), "失败也要释放租约");

        listFails = false;
        remote("dev", approval("dev", "801", NOW - DAY, 2, "u1"));
        assertEquals(1, service.runScheduled().created());
        assertEquals("SUCCESS", mapper.findState(CORP).getLastStatus());
    }

    @Test
    void manualRunIsNotHeldByTheThirtySecondRuleAfterAFailedRun() {
        listFails = true;
        assertThrows(IllegalArgumentException.class, () -> service.runManual("tester"));
        assertEquals("ERROR", mapper.findState(CORP).getLastStatus());

        // 时钟没走，离上一轮结束还不到 30 秒；上一轮失败，页面点「立即同步」应当马上重试。
        listFails = false;
        remote("dev", approval("dev", "802", NOW - DAY, 2, "u1"));
        var retry = service.runManual("tester");
        assertFalse(retry.skipped());
        assertEquals(1, retry.created());
        assertEquals("SUCCESS", mapper.findState(CORP).getLastStatus());
    }

    @Test
    void unreadableApprovalsAreSkippedAndRepeatedFailuresStopTheRun() {
        for (int i = 0; i < 7; i++) {
            remote("dev", approval("dev", "8" + i, NOW - DAY - i * 60, 2, "u1"));
        }
        unreadable.addAll(List.of("80", "81", "82", "83", "84", "86"));

        var first = service.runScheduled();
        assertEquals(5, first.failed());
        assertEquals(0, first.created());
        assertTrue(first.message().contains("连续 5 张读取失败"), first.message());
        assertEquals("SUCCESS", mapper.findState(CORP).getLastStatus(), "按企微限流处理，不算整轮失败");
        assertNull(mapper.findState(CORP).getLeaseOwner());

        unreadable.retainAll(Set.of("80", "86"));
        var second = service.runScheduled();
        assertEquals(5, second.created());
        assertEquals(2, second.failed(), "单张读失败不影响其余单，重试后能补上");
        assertTrue(second.message().startsWith("新增 5，更新 0，失败 2"), second.message());
    }

    @Test
    void stopsWhenLeaseIsTakenOverMidRun() {
        for (int i = 0; i < 40; i++) {
            remote("dev", approval("dev", "5" + String.format("%03d", i), NOW - DAY - i * 60, 2, "u1"));
        }
        // 第 16 次读详情之后模拟租约被别的实例抢走。
        doAnswer(call -> {
            clock.tick();
            String code = call.getArgument(2);
            detailCalls.add(code);
            if (detailCalls.size() > 15) {
                jdbc.update("UPDATE pm_intake_wecom_approval_sync_state SET lease_owner = 'thief' WHERE corp_id = ?", CORP);
            }
            return remote.get("dev").get(code);
        }).when(client).detail(any(), any(), any());

        var result = service.runScheduled();

        assertEquals(WecomApprovalSyncService.RENEW_EVERY_CALLS - listCalls, result.created(),
                "累计 20 次调用时续租失败，本轮停止：列表调用 + 这么多次详情");
        assertTrue(result.message().contains("同步租约已失效"), result.message());
        assertEquals("thief", mapper.findState(CORP).getLeaseOwner(), "不是自己的租约不能释放");
    }

    /** 下载附件时单次调用可能很慢：租约不能只按调用次数续，要按时间续，否则会被别的实例抢走造成重复同步。 */
    @Test
    void renewsTheLeaseByTimeWhenCallsAreSlow() {
        for (int i = 0; i < 40; i++) {
            remote("dev", approval("dev", "7" + String.format("%03d", i), NOW - DAY - i * 60, 2, "u1"));
        }
        clock.stepSeconds = WecomApprovalSyncService.LEASE_SECONDS / 2 - 5;
        doAnswer(call -> {
            clock.tick();
            String code = call.getArgument(2);
            detailCalls.add(code);
            if (detailCalls.size() >= 2) {
                jdbc.update("UPDATE pm_intake_wecom_approval_sync_state SET lease_owner = 'thief' WHERE corp_id = ?", CORP);
            }
            return remote.get("dev").get(code);
        }).when(client).detail(any(), any(), any());

        var result = service.runScheduled();

        assertTrue(result.message().contains("同步租约已失效"), result.message());
        assertEquals(2, result.created(), "列表调用加两次详情之后租约被抢，下一次调用按时间续租失败即停，只入库这两张");
        assertTrue(result.created() + listCalls < WecomApprovalSyncService.RENEW_EVERY_CALLS,
                "远没到按次数续租的时候就停了：实际调用 " + (result.created() + listCalls) + " 次");
        assertEquals("thief", mapper.findState(CORP).getLeaseOwner());
    }

    @Test
    void disabledFeatureMakesScheduledRunNoopButManualRunReportsIt() {
        when(config.findPlainValue(GROUP, "enabled")).thenReturn("false");

        var scheduled = service.runScheduled();
        assertTrue(scheduled.skipped());
        assertTrue(scheduled.message().contains("尚未启用"));
        assertNull(mapper.findState(CORP));
        var manual = assertThrows(IllegalArgumentException.class, () -> service.runManual("tester"));
        assertTrue(manual.getMessage().contains("尚未启用"));
        verifyNoInteractions(client);
    }

    @Test
    void lookbackDaysComeFromConfigurationWithSafeFallbacks() {
        service.runScheduled();
        assertEquals(NOW - 365 * DAY, historySince(), "未配置用缺省 365");

        lookback = "abc";
        clock.advance(5);
        service.runScheduled();
        assertEquals(NOW - 365 * DAY, historySince(), "非法值用缺省 365，起点不变");

        lookback = "-5";
        clock.advance(5);
        service.runScheduled();
        assertEquals(NOW - 365 * DAY, historySince(), "负数用缺省 365，起点不变");

        lookback = "0";
        clock.advance(5);
        service.runScheduled();
        assertEquals(WecomApprovalSyncService.UNBOUNDED_SINCE, historySince(), "0 回溯到固定下限");

        lookback = "10";
        clock.advance(5);
        service.runScheduled();
        assertEquals(WecomApprovalSyncService.UNBOUNDED_SINCE, historySince(), "回溯起点只往前挪，配置调小不缩回");
    }

    // ---- REQ-47e72fa4 v1.2、v1.3：正文与附件随单据一起入库 ----

    /** 每读到一张单的详情，正文（部门、表单字段、审批意见、流程备注）与附件文件一起入库；素材标识只留在同步表，不对外。 */
    @Test
    void storesTheFormContentAndDownloadsTheAttachments() {
        when(config.findPlainValue(GROUP, "department.8")).thenReturn("配置里的部门");
        remote("dev", detailed("dev", "910", NOW - DAY, 2));
        ObjectNode unmapped = detailed("dev", "911", NOW - DAY, 2);
        ((ObjectNode) unmapped.path("applyer")).put("partyid", 9);
        remote("dev", unmapped);

        var result = service.runScheduled();

        assertEquals(2, result.created());
        assertEquals(0, result.failed());
        WecomApprovalRecordEntity row = row("910");
        assertEquals(WecomApproval.ContentStatus.SYNCED.code, row.getContentStatus());
        List<AttachmentEntity> files = attachmentRows(row.getId());
        assertEquals(1, files.size());
        assertEquals(AttachmentService.WECOM_APPROVAL_ATTACHMENT, files.get(0).getBizType());
        assertEquals(row.getId(), files.get(0).getBizId());
        assertEquals("需求说明.pdf", files.get(0).getFileName());
        assertEquals("application/pdf", files.get(0).getContentType());
        assertArrayEquals(content("MEDIA-ID-1"), files.get(0).getFileContent());
        assertEquals(new WecomApproval.Content("配置里的部门",
                List.of(new IntakeStructuredField("需求描述", "做一件事"), new IntakeStructuredField("附件", "需求说明.pdf")),
                List.of("同意，按方案做"), List.of("流程事项"),
                List.of(new WecomApproval.Attachment("需求说明.pdf", files.get(0).getId(), (long) content("MEDIA-ID-1").length,
                        AttachmentService.sha256(content("MEDIA-ID-1")), WecomApprovalContent.SYNCED, null))),
                publicContent("910"));
        assertEquals("企微里的部门", publicContent("911").department(), "没配映射时用企微给的部门名");
        assertTrue(row.getContentJson().contains("MEDIA-ID-1"), "素材标识留在同步表里，用来去重与补下载");
        assertFalse(json.writeValueAsString(publicContent("910")).contains("MEDIA-ID-1"), "对外的正文不带素材标识");
    }

    /** 加正文、附件列之前同步的存量行：摘要没变也补正文、下载附件，计入更新，审批人不重写。 */
    @Test
    void backfillsContentAndAttachmentsOfRowsSyncedBeforeTheColumnsExisted() {
        ObjectNode info = detailed("dev", "920", NOW - 5 * DAY, 2);
        remote("dev", info);
        long legacy = seedApproval("920", "DEVELOPMENT", NOW - 5 * DAY, 2, NOW - 60);
        jdbc.update("UPDATE pm_intake_wecom_approval SET detail_hash = ? WHERE id = ?", hashOf(info), legacy);
        seedApprover(legacy, "old-approver");

        var result = service.runScheduled();

        assertEquals(0, result.created());
        assertEquals(1, result.updated(), "刚读过不久的存量行也立即补，不用等到满 24 小时");
        assertEquals(0, result.failed());
        assertEquals(List.of("MEDIA-ID-1"), downloadCalls);
        assertEquals(WecomApproval.ContentStatus.SYNCED.code, row("920").getContentStatus());
        assertEquals(NOW, row("920").getDetailSyncedAt());
        assertEquals(List.of("old-approver"), approversOf("920"), "摘要没变只补正文与附件，审批人不重写");

        // 正文与附件都有了、摘要没变：24 小时内不再重读
        clock.advance(HOUR);
        service.runScheduled();
        assertEquals(1, Collections.frequency(detailCalls, "920"));

        // 单据后来有变化（多了流程备注）：正文随概要一起更新，已入库的附件不重复下载，审批人重写
        info.putArray("comments").addObject().put("commentcontent", "补充说明");
        clock.advance(25 * HOUR);
        var changed = service.runScheduled();
        assertEquals(1, changed.updated());
        assertEquals(List.of("补充说明"), publicContent("920").comments());
        assertEquals(1, downloadCalls.size());
        assertEquals(List.of("u1"), approversOf("920"));
    }

    /** 正文解析失败不丢概要、不猜内容：正文留空并记一次失败，按普通规则重读。 */
    @Test
    void keepsTheSummaryWhenTheContentIsNotParsable() {
        ObjectNode info = detailed("dev", "930", NOW - DAY, 2);
        ObjectNode files = (ObjectNode) info.path("apply_data").path("contents").get(1).path("value");
        files.put("files", "not-an-array");
        remote("dev", info);

        var first = service.runScheduled();

        assertEquals(1, first.created());
        assertEquals(1, first.failed());
        assertTrue(first.message().startsWith("新增 1，更新 0，失败 1"), first.message());
        assertEquals("SUCCESS", mapper.findState(CORP).getLastStatus(), "概要照常入库，不算整轮失败");
        assertEquals(2, row("930").getStatus());
        assertNull(row("930").getContentJson());
        assertEquals(WecomApproval.ContentStatus.FAILED.code, row("930").getContentStatus());
        assertTrue(downloadCalls.isEmpty(), "没有正文就不知道有哪些附件，不去下载");

        clock.advance(HOUR);
        assertEquals(0, service.runScheduled().failed(), "刚读过，本轮不重读");
        assertEquals(1, Collections.frequency(detailCalls, "930"));

        clock.advance(25 * HOUR);
        assertEquals(1, service.runScheduled().failed(), "满 24 小时按普通规则重读一次，仍失败");
        assertEquals(2, Collections.frequency(detailCalls, "930"));

        // 企微侧数据恢复正常后补上
        files.putArray("files").addObject().put("file_id", "MEDIA-ID-1").put("file_name", "需求说明.pdf");
        clock.advance(25 * HOUR);
        var recovered = service.runScheduled();
        assertEquals(0, recovered.failed());
        assertEquals(WecomApproval.ContentStatus.SYNCED.code, row("930").getContentStatus());
        assertEquals(1, publicContent("930").attachments().size());
    }

    /** 每个附件只下载一次：详情没变不重复下载，详情新增附件时只下载新的。 */
    @Test
    void downloadsEachAttachmentOnceAndOnlyNewOnesWhenTheDetailChanges() {
        ObjectNode info = detailed("dev", "940", NOW - DAY, 1);
        remote("dev", info);
        service.runScheduled();
        assertEquals(List.of("MEDIA-ID-1"), downloadCalls);

        // 审批中的单每轮都重读详情：附件没变就不再下载
        clock.advance(HOUR);
        service.runScheduled();
        assertEquals(List.of("MEDIA-ID-1"), downloadCalls);

        // 新增一条带附件的流程备注：只下载新附件
        info.putArray("comments").addObject().put("commentcontent", "补充材料").putArray("media_ids").add("MEDIA-ID-2");
        clock.advance(HOUR);
        var changed = service.runScheduled();
        assertEquals(1, changed.updated());
        assertEquals(List.of("MEDIA-ID-1", "MEDIA-ID-2"), downloadCalls);
        assertEquals(WecomApproval.ContentStatus.SYNCED.code, row("940").getContentStatus());
        assertEquals(2, attachmentRows(row("940").getId()).size());
        assertEquals(List.of("需求说明.pdf", "附件2"), publicContent("940").attachments().stream()
                .map(WecomApproval.Attachment::fileName).toList(), "备注附件企微不给文件名，用序号兜底");
    }

    /** 一个附件下载失败只让它自己记为失败并说明原因，单据其余内容照常可用；满 1 小时后重试。 */
    @Test
    void marksAFailedAttachmentAndRetriesItAfterAnHour() {
        remote("dev", detailed("dev", "950", NOW - 300 * DAY, 2));
        undownloadable.add("MEDIA-ID-1");

        var first = service.runScheduled();

        assertEquals(1, first.created());
        assertEquals(1, first.failed());
        WecomApprovalRecordEntity row = row("950");
        assertEquals(WecomApproval.ContentStatus.PARTIAL.code, row.getContentStatus());
        WecomApproval.Attachment attachment = publicContent("950").attachments().get(0);
        assertEquals("FAILED", attachment.status());
        assertEquals("企微附件不存在或已失效", attachment.note());
        assertNull(attachment.attachmentId());
        assertEquals("做一件事", publicContent("950").fields().get(0).value(), "表单正文照常可用");
        assertTrue(attachmentRows(row.getId()).isEmpty());

        // 没满 1 小时不重试
        clock.advance(30 * 60);
        service.runScheduled();
        assertEquals(List.of("MEDIA-ID-1"), downloadCalls);

        // 满 1 小时重试，企微侧恢复后补上
        undownloadable.clear();
        clock.advance(31 * 60);
        var retried = service.runScheduled();
        assertEquals(0, retried.failed());
        assertEquals(WecomApproval.ContentStatus.SYNCED.code, row("950").getContentStatus());
        assertEquals(2, downloadCalls.size());
        assertEquals(1, attachmentRows(row.getId()).size());
    }

    /** 同一个附件试了 3 次仍失败就不再自动重试，避免坏数据每轮都消耗预算。 */
    @Test
    void stopsRetryingAnAttachmentAfterThreeFailedAttempts() {
        remote("dev", detailed("dev", "951", NOW - 300 * DAY, 2));
        undownloadable.add("MEDIA-ID-1");
        service.runScheduled();
        clock.advance(61 * 60);
        service.runScheduled();
        clock.advance(61 * 60);
        service.runScheduled();
        assertEquals(3, downloadCalls.size());
        assertEquals(WecomApproval.ContentStatus.INCOMPLETE.code, row("951").getContentStatus());
        assertEquals(3, WecomApprovalContent.fromJson(row("951").getContentJson()).attachments().get(0).attempts());

        clock.advance(25 * HOUR);
        service.runScheduled();
        assertEquals(3, downloadCalls.size(), "重试用完不再自动重试");
    }

    /** 一轮的时间预算在下载途中用完：已入库的附件和进度都保留，下一轮只补剩下的，不重复下载。 */
    @Test
    void resumesDownloadingNextRoundWithoutRedownloading() {
        when(config.findPlainValue(GROUP, "operationsTemplateId")).thenReturn(null);
        remote("dev", detailed("dev", "960", NOW - DAY, 2, "MEDIA-ID-1", "MEDIA-ID-2", "MEDIA-ID-3"));
        // 每次调用过去 10 分钟：列表、详情、第 1 个附件之后时间预算用完
        clock.stepSeconds = WecomApprovalSyncService.SCHEDULED_TIME_BUDGET / 3;

        var first = service.runScheduled();

        assertTrue(first.message().contains("本轮时间用完"), first.message());
        assertEquals(1, first.created());
        assertEquals(List.of("MEDIA-ID-1"), downloadCalls);
        assertEquals(WecomApproval.ContentStatus.PENDING.code, row("960").getContentStatus());
        assertEquals(1, attachmentRows(row("960").getId()).size());

        clock.stepSeconds = 0;
        var second = service.runScheduled();
        assertEquals(List.of("MEDIA-ID-1", "MEDIA-ID-2", "MEDIA-ID-3"), downloadCalls, "已入库的附件不重复下载，只补剩下的");
        assertEquals(0, second.created());
        assertEquals(1, second.updated());
        assertEquals(WecomApproval.ContentStatus.SYNCED.code, row("960").getContentStatus());
        assertEquals(3, attachmentRows(row("960").getId()).size());
    }

    @Test
    void onlyAnExplicitMediaSizeErrorCreatesANoticeAndOtherFilesStillDownload() {
        ObjectNode info = detailed("dev", "961", NOW - DAY, 1);
        ((ObjectNode) info.path("sp_record").get(0).path("details").get(0)).put("media_id", "MEDIA-ID-2");
        info.putArray("comments").addObject().putArray("media_ids").add("MEDIA-ID-3").add("MEDIA-ID-4");
        remote("dev", info);
        oversized.addAll(List.of("MEDIA-ID-1", "MEDIA-ID-2", "MEDIA-ID-3"));
        when(client.mediaFilename(any(), any(), eq("MEDIA-ID-2"))).thenReturn("D:\\目录\\审批\r意见.zip");
        when(client.mediaFilename(any(), any(), eq("MEDIA-ID-3"))).thenReturn("MEDIA-ID-3.zip");

        assertEquals(0, service.runScheduled().failed());
        var files = publicContent("961").attachments();
        assertEquals(List.of("需求说明.pdf", "审批意见.zip", "附件3", "附件4"), files.stream()
                .map(WecomApproval.Attachment::fileName).toList());
        for (var notice : files.subList(0, 3)) {
            assertEquals("OVERSIZED", notice.status());
            assertEquals("文件过大，未下载，请到企微审批原单查看（企微错误码 830002）", notice.note());
            assertNull(notice.attachmentId());
            assertNull(notice.fileSize());
            assertNull(notice.fileSha256());
        }
        assertFalse(json.writeValueAsString(files).contains("MEDIA-ID"));
        assertEquals("SYNCED", files.get(3).status());
        assertEquals(1, attachmentRows(row("961").getId()).size());
        assertEquals(WecomApproval.ContentStatus.INCOMPLETE.code, row("961").getContentStatus());

        info.put("sp_status", 2);
        clock.advance(HOUR);
        service.runScheduled();
        assertEquals(files, publicContent("961").attachments(), "审批状态变化不应重复尝试同一份大附件");
        assertEquals(List.of("MEDIA-ID-1", "MEDIA-ID-2", "MEDIA-ID-3", "MEDIA-ID-4"), downloadCalls);
        verify(client, times(2)).mediaFilename(any(), any(), any());
        verify(client, never()).mediaFilename(any(), any(), eq("MEDIA-ID-1"));
    }

    @Test
    void savesTheNoticeBeforeAnOptionalFileNameRequestCanExhaustTheBudget() {
        when(config.findPlainValue(GROUP, "operationsTemplateId")).thenReturn(null);
        var info = detailed("dev", "962", NOW - DAY, 1);
        info.putArray("comments").addObject().putArray("media_ids").add("MEDIA-ID-2").add("MEDIA-ID-3");
        remote("dev", info);
        oversized.add("MEDIA-ID-2");
        // 列表、详情、普通附件、830002 响应，下一次取名请求前预算用完。
        clock.stepSeconds = WecomApprovalSyncService.SCHEDULED_TIME_BUDGET / 4;
        assertTrue(service.runScheduled().message().contains("本轮时间用完"));
        assertEquals("OVERSIZED", publicContent("962").attachments().get(1).status());
        assertEquals("附件2", publicContent("962").attachments().get(1).fileName());
        assertEquals(WecomApproval.ContentStatus.PENDING.code, row("962").getContentStatus());
        clock.stepSeconds = 0;
        service.runScheduled();
        assertEquals(List.of("MEDIA-ID-1", "MEDIA-ID-2", "MEDIA-ID-3"), downloadCalls);
        verify(client, never()).mediaFilename(any(), any(), any());
        assertEquals(WecomApproval.ContentStatus.INCOMPLETE.code, row("962").getContentStatus());
        assertEquals(2, attachmentRows(row("962").getId()).size());
    }

    @Test
    void rechecksOnlyExhaustedLegacyErrorsOnceAndKeepsCompletedFilesAcrossInterruption() {
        when(config.findPlainValue(GROUP, "operationsTemplateId")).thenReturn(null);
        var info = detailed("dev", "963", NOW - 6 * DAY, 2);
        info.putArray("comments").addObject().putArray("media_ids")
                .add("MEDIA-ID-2").add("MEDIA-ID-3").add("MEDIA-ID-4");
        remote("dev", info);
        undownloadable.addAll(List.of("MEDIA-ID-2", "MEDIA-ID-3", "MEDIA-ID-4"));
        service.runScheduled();
        var row = row("963");
        var stored = WecomApprovalContent.fromJson(row.getContentJson());
        var previous = stored.attachments();
        var legacy = stored.with(List.of(previous.get(0), previous.get(1).gaveUp(LEGACY_DOWNLOAD_ERROR),
                previous.get(2).gaveUp(LEGACY_DOWNLOAD_ERROR), previous.get(3).gaveUp("企微应用缺少审批读取权限，请联系管理员")));
        mapper.updateContent(row.getId(), WecomApprovalContent.toJson(legacy), legacy.status().code);
        downloadCalls.clear();
        undownloadable.clear();
        oversized.add("MEDIA-ID-2");
        doAnswer(call -> {
            downloadCalls.add("MEDIA-ID-3");
            throw new IllegalArgumentException(LEGACY_DOWNLOAD_ERROR);
        }).when(client).download(any(), any(), eq("MEDIA-ID-3"), anyInt());

        // 已结束且未满一天的审批单不为旧错误额外发请求。
        clock.advance(HOUR);
        service.runScheduled();
        assertTrue(downloadCalls.isEmpty());
        clock.advance(DAY);
        clock.stepSeconds = WecomApprovalSyncService.SCHEDULED_TIME_BUDGET / 2;
        assertTrue(service.runScheduled().message().contains("本轮时间用完"));
        assertEquals(WecomApproval.ContentStatus.PENDING.code, row("963").getContentStatus());
        assertTrue(downloadCalls.isEmpty());
        clock.stepSeconds = 0;
        assertEquals(1, service.runScheduled().failed());
        var files = WecomApprovalContent.fromJson(row("963").getContentJson()).attachments();
        assertEquals(previous.get(0), files.get(0));
        assertEquals("OVERSIZED", files.get(1).status());
        assertEquals("附件2", files.get(1).fileName());
        assertEquals("FAILED", files.get(2).status());
        assertEquals(4, files.get(2).attempts());
        assertEquals(legacy.attachments().get(3), files.get(3));
        assertEquals(1, attachmentRows(row.getId()).size());
        clock.advance(DAY);
        service.runScheduled();
        assertEquals(List.of("MEDIA-ID-2", "MEDIA-ID-3"), downloadCalls);
        verify(client).mediaFilename(any(), any(), eq("MEDIA-ID-2"));
    }

    @Test
    void unknownUnsafeOrOverlongMediaNamesUseTheProvidedFallback() {
        assertNull(WecomApprovalContent.safeMediaName("../..", "MEDIA-ID", null));
        assertNull(WecomApprovalContent.safeMediaName(null, "MEDIA-ID", null));
        assertEquals("附件1", WecomApprovalContent.safeMediaName("a".repeat(256), "MEDIA-ID", "附件1"));
        assertEquals("附件1", WecomApprovalContent.safeMediaName("目录/MEDIA-ID.pdf", "MEDIA-ID", "附件1"));
    }

    /** 一张单的附件总大小上限 50 MB（与页面收录一致）：超出的附件不再下载，如实标记，不算读取失败。 */
    @Test
    void givesUpAttachmentsBeyondTheTotalSizeOfOneApproval() {
        bytes.put("MEDIA-ID-1", new byte[WecomApprovalSyncService.ATTACHMENT_LIMIT]);
        bytes.put("MEDIA-ID-2", new byte[WecomApprovalSyncService.ATTACHMENT_LIMIT]);
        bytes.put("MEDIA-ID-3", new byte[WecomApprovalSyncService.ATTACHMENT_LIMIT]);
        remote("dev", detailed("dev", "970", NOW - DAY, 2, "MEDIA-ID-1", "MEDIA-ID-2", "MEDIA-ID-3"));

        var result = service.runScheduled();

        assertEquals(1, result.created());
        assertEquals(0, result.failed());
        assertEquals(List.of("MEDIA-ID-1", "MEDIA-ID-2", "MEDIA-ID-3"), downloadCalls, "第 3 个附件试过了，但只剩 10 MB 余量放不下");
        assertEquals(2, attachmentRows(row("970").getId()).size());
        List<WecomApproval.Attachment> attachments = publicContent("970").attachments();
        assertEquals(List.of("SYNCED", "SYNCED", "FAILED"), attachments.stream()
                .map(WecomApproval.Attachment::status).toList());
        assertTrue(attachments.get(2).note().contains("50 MB"), attachments.get(2).note());
        assertEquals(WecomApproval.ContentStatus.INCOMPLETE.code, row("970").getContentStatus(),
                "放不下的附件不重试：重试也放不下");
    }

    /** 单个附件超过 20 MB：直接记为不再重试并说明原因，不算读取失败。 */
    @Test
    void givesUpAFileBeyondTheSingleAttachmentLimitWithoutRetrying() {
        bytes.put("MEDIA-ID-1", new byte[WecomApprovalSyncService.ATTACHMENT_LIMIT + 1]);
        remote("dev", detailed("dev", "971", NOW - DAY, 2));

        var result = service.runScheduled();

        assertEquals(1, result.created());
        assertEquals(0, result.failed());
        WecomApproval.Attachment attachment = publicContent("971").attachments().get(0);
        assertEquals("FAILED", attachment.status());
        assertEquals("附件超过单个附件 20 MB 的上限，未同步", attachment.note());
        assertEquals(WecomApproval.ContentStatus.INCOMPLETE.code, row("971").getContentStatus());
        assertTrue(attachmentRows(row("971").getId()).isEmpty());

        clock.advance(25 * HOUR);
        service.runScheduled();
        assertEquals(List.of("MEDIA-ID-1"), downloadCalls, "放不下的附件不再下载");
    }

    /**
     * 一张单只剩不到 20 MB 额度时，小附件下载失败多半是临时问题（素材失效、限流、网络），
     * 不能因为额度不足就当成放不下而放弃。
     */
    @Test
    void retriesATransientFailureEvenWhenLittleOfTheTotalBudgetIsLeft() {
        bytes.put("MEDIA-ID-1", new byte[WecomApprovalSyncService.ATTACHMENT_LIMIT]);
        bytes.put("MEDIA-ID-2", new byte[15 * 1024 * 1024]);
        undownloadable.add("MEDIA-ID-3");
        remote("dev", detailed("dev", "972", NOW - DAY, 2, "MEDIA-ID-1", "MEDIA-ID-2", "MEDIA-ID-3"));

        var first = service.runScheduled();

        assertEquals(2, attachmentRows(row("972").getId()).size());
        assertEquals(1, first.failed());
        WecomApproval.Attachment attachment = publicContent("972").attachments().get(2);
        assertEquals("FAILED", attachment.status());
        assertEquals("企微附件不存在或已失效", attachment.note(), "失败原因是企微给的，不添油加醋");
        assertEquals(WecomApproval.ContentStatus.PARTIAL.code, row("972").getContentStatus(), "还有重试机会");
        assertEquals(1, WecomApprovalContent.fromJson(row("972").getContentJson()).attachments().get(2).attempts());

        undownloadable.clear();
        clock.advance(61 * 60);
        var retried = service.runScheduled();
        assertEquals(0, retried.failed());
        assertEquals(WecomApproval.ContentStatus.SYNCED.code, row("972").getContentStatus());
        assertEquals(List.of("MEDIA-ID-1", "MEDIA-ID-2", "MEDIA-ID-3", "MEDIA-ID-3"), downloadCalls);
    }

    /** 审批中的单每轮都会重读详情，失败的附件也要满 1 小时才重试，不然限流时每轮都在撞。 */
    @Test
    void waitsAnHourBeforeRetryingAFailedAttachmentOfAnInflightApproval() {
        remote("dev", detailed("dev", "973", NOW - DAY, 1));
        undownloadable.add("MEDIA-ID-1");
        service.runScheduled();
        assertEquals(WecomApproval.ContentStatus.PARTIAL.code, row("973").getContentStatus());

        clock.advance(30 * 60);
        service.runScheduled();
        assertEquals(2, Collections.frequency(detailCalls, "973"), "审批中的单这一轮确实重读了详情");
        assertEquals(List.of("MEDIA-ID-1"), downloadCalls, "没满 1 小时，重读了也不重试");
        assertEquals(WecomApproval.ContentStatus.PARTIAL.code, row("973").getContentStatus());

        undownloadable.clear();
        clock.advance(31 * 60);
        service.runScheduled();
        assertEquals(List.of("MEDIA-ID-1", "MEDIA-ID-1"), downloadCalls, "满 1 小时后重试");
        assertEquals(WecomApproval.ContentStatus.SYNCED.code, row("973").getContentStatus());
    }

    /** 详情里已经不再引用的附件，文件跟着删掉，不留孤儿。 */
    @Test
    void deletesAttachmentFilesTheDetailNoLongerReferences() {
        ObjectNode info = detailed("dev", "980", NOW - DAY, 2);
        remote("dev", info);
        service.runScheduled();
        long id = row("980").getId();
        long oldAttachment = attachmentRows(id).get(0).getId();

        ((ObjectNode) info.path("apply_data").path("contents").get(1).path("value").path("files").get(0))
                .put("file_id", "MEDIA-ID-9");
        clock.advance(25 * HOUR);
        var changed = service.runScheduled();

        assertEquals(1, changed.updated());
        assertEquals(List.of("MEDIA-ID-1", "MEDIA-ID-9"), downloadCalls);
        assertEquals(1, attachmentRows(id).size());
        assertNotEquals(oldAttachment, attachmentRows(id).get(0).getId());
        assertNull(attachmentMapper.findByIdWithContent(oldAttachment), "不再引用的附件文件已删除");
    }

    /** 企微下载响应有时把素材标识当文件名返回：这时用详情里的文件名。 */
    @Test
    void usesTheDetailFileNameWhenTheDownloadNameIsTheMediaId() {
        downloadNames.put("MEDIA-ID-00000001", "MEDIA-ID-00000001.pdf");
        remote("dev", detailed("dev", "981", NOW - DAY, 2, "MEDIA-ID-00000001"));

        service.runScheduled();

        assertEquals("需求说明.pdf", attachmentRows(row("981").getId()).get(0).getFileName());
    }

    private byte[] content(String mediaId) {
        return bytes.getOrDefault(mediaId, ("内容:" + mediaId).getBytes(StandardCharsets.UTF_8));
    }

    private WecomApproval.Content publicContent(String code) {
        return WecomApprovalContent.fromJson(row(code).getContentJson()).toPublic();
    }

    /** 带表单字段、附件、审批意见和流程备注的企微详情，部门取企微给的 party_name；fileIds 为附件控件的素材标识。 */
    private ObjectNode detailed(String template, String code, long applyTime, int status, String... fileIds) {
        ObjectNode info = approval(template, code, applyTime, status, "u1");
        ((ObjectNode) info.path("applyer")).put("partyid", 8).put("party_name", "企微里的部门");
        ArrayNode contents = info.putObject("apply_data").putArray("contents");
        ObjectNode textarea = contents.addObject();
        textarea.put("control", "Textarea");
        textarea.putArray("title").addObject().put("text", "需求描述");
        textarea.putObject("value").put("text", "做一件事");
        ObjectNode file = contents.addObject();
        file.put("control", "File");
        file.putArray("title").addObject().put("text", "附件");
        ArrayNode files = file.putObject("value").putArray("files");
        for (String fileId : fileIds.length == 0 ? new String[]{"MEDIA-ID-1"} : fileIds) {
            files.addObject().put("file_id", fileId).put("file_name", "需求说明.pdf");
        }
        ((ObjectNode) info.path("sp_record").get(0).path("details").get(0)).put("speech", "同意，按方案做");
        info.putArray("comments").addObject().put("commentcontent", "流程事项");
        return info;
    }

    private String hashOf(ObjectNode info) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(info)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void approversMergeBothFlowStructuresAndKeepLatestStep() {
        ObjectNode info = (ObjectNode) json.readTree("""
                {"sp_no":"1","sp_record":[
                   {"details":[{"approver":{"userid":"a"},"sp_status":4,"sptime":1700000100},
                               {"approver":{"userid":"b"},"sp_status":1,"sptime":0}]},
                   {"details":[{"approver":{"userid":"a"},"sp_status":2,"sptime":1700000200},
                               {"approver":{"userid":"bad user!"},"sp_status":2,"sptime":0}]}],
                 "process_list":{"node_list":[
                   {"node_type":1,"sub_node_list":[{"userid":"c","sp_yj":1,"sptime":0}]},
                   {"node_type":2,"sub_node_list":[{"userid":"cc","sp_yj":1,"sptime":0}]},
                   {"node_type":3,"sub_node_list":[{"userid":"doer","sp_yj":1,"sptime":0}]}]}}
                """);

        List<WecomApprovalSyncService.Approver> approvers = WecomApprovalSyncService.approvers(info);

        assertEquals(List.of("a", "b", "c"), approvers.stream().map(WecomApprovalSyncService.Approver::userid).toList(),
                "非法账号和抄送、办理节点都不算");
        assertEquals(1, approvers.get(0).nodeIndex());
        assertEquals(2, approvers.get(0).stepStatus(), "同一人多次出现取最近一次操作的状态");
        assertEquals(1700000200L, approvers.get(0).operatedAt());
        assertEquals(1, approvers.get(1).nodeIndex());
        assertEquals(1, approvers.get(2).nodeIndex());
        assertTrue(WecomApprovalSyncService.approvers(json.readTree("{\"sp_no\":\"2\"}")).isEmpty());
    }

    // ---------- REQ-c90e9b73：提出人、部门按企微通讯录解析 ----------

    /** 正文已同步完、提出人还是待核实的行（没有附件）。 */
    private static final String UNRESOLVED_CONTENT =
            "{\"department\":\"待核实\",\"fields\":[],\"opinions\":[],\"comments\":[],\"attachments\":[]}";

    /**
     * 详情摘要没变的已同步行，提出人或部门从待核实解析出来：只重写这两项并推进读取时间，审批人不重写，
     * 计入更新和回填；下一轮不再读这张单。
     */
    @Test
    void resolvesApplicantAndDepartmentFromTheDirectoryWhenTheDetailIsUnchanged() {
        ObjectNode info = approval("dev", "601", NOW - 5 * DAY, 2, "approver");
        ((ObjectNode) info.path("applyer")).put("partyid", 8);
        remote("dev", info);
        long id = seedApproval("601", "DEVELOPMENT", NOW - 5 * DAY, 2, NOW - 2 * DAY,
                UNRESOLVED_CONTENT, WecomApproval.ContentStatus.SYNCED.code);
        jdbc.update("UPDATE pm_intake_wecom_approval SET applicant_name = ?, detail_hash = ? WHERE id = ?",
                "待核实", hashOf(info), id);
        seedApprover(id, "approver");
        directory(Map.of("applicant-601", "张三"), Map.of("8", "研发部"));

        var result = service.runScheduled();

        assertEquals(0, result.created());
        assertEquals(1, result.updated());
        assertEquals(0, result.failed());
        WecomApprovalRecordEntity row = row("601");
        assertEquals("张三", row.getApplicantName());
        assertEquals("研发部", WecomApprovalContent.fromJson(row.getContentJson()).department());
        assertEquals(hashOf(info), row.getDetailHash(), "详情摘要没变");
        assertEquals(NOW, row.getDetailSyncedAt());
        assertEquals(WecomApproval.ContentStatus.SYNCED.code, row.getContentStatus());
        assertEquals(List.of("approver"), approversOf("601"), "审批人不重写");
        assertTrue(result.message().contains("提出人或部门回填 1 张"), result.message());
        assertFalse(result.message().contains("需求回填"), result.message());
        verify(contactClient, times(1)).members(CORP, "mock-only");
        verify(contactClient, times(1)).departments(CORP, "mock-only");

        clock.advance(HOUR);
        var second = service.runScheduled();
        assertEquals(1, Collections.frequency(detailCalls, "601"), "近 31 天已结束的单，解析后等下次到了一天的间隔再读");
        assertEquals(0, second.updated());
        assertFalse(second.message().contains("回填"), second.message());
    }

    /** 通讯录临时读不到时重读已是具体值的行，不把提出人、部门改回待核实；详情变了走整行更新时也一样。 */
    @Test
    void neverReplacesAResolvedIdentityWithThePlaceholder() {
        ObjectNode info = approval("dev", "602", NOW - DAY, 1, "approver");
        ((ObjectNode) info.path("applyer")).put("partyid", 8);
        remote("dev", info);
        long id = seedApproval("602", "DEVELOPMENT", NOW - DAY, 1, NOW, SYNCED_CONTENT,
                WecomApproval.ContentStatus.SYNCED.code);
        jdbc.update("UPDATE pm_intake_wecom_approval SET applicant_name = ?, detail_hash = ? WHERE id = ?",
                "张三", hashOf(info), id);
        directoryDown();

        // 审批中：下一轮就会重读；详情没变。
        clock.advance(1);
        var unchanged = service.runScheduled();
        assertEquals("张三", row("602").getApplicantName());
        assertEquals("研发部", WecomApprovalContent.fromJson(row("602").getContentJson()).department());
        assertEquals(0, unchanged.updated());
        assertFalse(unchanged.message().contains("回填"), unchanged.message());

        // 审批通过，详情变了：整行更新，提出人、部门照样保留。
        info.put("sp_status", 2);
        clock.advance(1);
        var changed = service.runScheduled();
        assertEquals(2, row("602").getStatus());
        assertEquals("张三", row("602").getApplicantName());
        assertEquals("研发部", WecomApprovalContent.fromJson(row("602").getContentJson()).department());
        assertEquals(1, changed.updated());
        assertFalse(changed.message().contains("回填"), changed.message());
        verify(contactClient, times(1)).members(any(), any());
    }

    /** 通讯录读不到：同步照常完成，状态不是 ERROR，提出人、部门保持待核实。 */
    @Test
    void aDirectoryFailureNeitherFailsTheRunNorStopsTheSync() {
        directoryDown();
        ObjectNode info = approval("dev", "603", NOW - DAY, 1, "u1");
        ((ObjectNode) info.path("applyer")).put("partyid", 8);
        remote("dev", info);

        var result = service.runScheduled();

        assertFalse(result.skipped());
        assertEquals(1, result.created());
        assertEquals(0, result.failed());
        assertEquals("SUCCESS", mapper.findState(CORP).getLastStatus());
        assertEquals("待核实", row("603").getApplicantName());
        assertEquals("待核实", WecomApprovalContent.fromJson(row("603").getContentJson()).department());
        assertFalse(result.message().contains("回填"), result.message());
    }

    /** 提出人还是待核实的行每天重读一次，哪怕已结束超过 31 天；解析出来之后就不再因为这一条被重读。 */
    @Test
    void rereadsUnresolvedApplicantsOnceADayUntilTheyResolve() {
        ObjectNode info = approval("dev", "604", NOW - 100 * DAY, 2, "u1");
        remote("dev", info);
        long id = seedSyncedApproval("604", "DEVELOPMENT", NOW - 100 * DAY, 2, NOW - 2 * DAY);
        jdbc.update("UPDATE pm_intake_wecom_approval SET applicant_name = ?, detail_hash = ? WHERE id = ?",
                "待核实", hashOf(info), id);

        service.runScheduled();
        assertEquals(List.of("604"), detailCalls, "已结束超过 31 天的单，提出人没解析出来也要读");
        assertEquals(NOW, row("604").getDetailSyncedAt());
        assertEquals("待核实", row("604").getApplicantName(), "通讯录是空的，读完还是待核实");

        clock.advance(HOUR);
        service.runScheduled();
        assertEquals(1, detailCalls.size(), "刚读过不到一天，不重复读");

        directory(Map.of("applicant-604", "李四"), Map.of());
        clock.advance(DAY);
        var third = service.runScheduled();
        assertEquals(2, detailCalls.size(), "满一天再读，这次从通讯录里找到了");
        assertEquals("李四", row("604").getApplicantName());
        assertTrue(third.message().contains("提出人或部门回填 1 张"), third.message());

        clock.advance(DAY);
        service.runScheduled();
        assertEquals(2, detailCalls.size(), "解析出来之后不再因为这一条被重读");
    }

    /**
     * 对账：仍是待核实的已收录需求按审批单当前的值回填；来源键不是本企业、或同步表里没有这张单的跳过；
     * 单条出错只记告警并继续，下一轮再试；对账不调企微。
     */
    @Test
    void reconcileBackfillsImportedIntakesFromTheApprovalRows() {
        ObjectNode info = approval("dev", "605", NOW - DAY, 1, "u1");
        ((ObjectNode) info.path("applyer")).put("partyid", 8);
        remote("dev", info);
        long other = seedSyncedApproval("606", "DEVELOPMENT", NOW - 100 * DAY, 2, NOW);
        jdbc.update("UPDATE pm_intake_wecom_approval SET applicant_name = ? WHERE id = ?", "王五", other);
        directory(Map.of("applicant-605", "张三"), Map.of("8", "研发部"));
        when(intakeMapper.findImportedAwaitingIdentity(WecomApprovalMaterial.SOURCE, "待核实",
                WecomApprovalSyncService.RECONCILE_LIMIT)).thenReturn(List.of(
                awaiting(7L, "WECOM:" + CORP + ":605"),
                awaiting(8L, "WECOM:" + CORP + ":never-synced"),
                awaiting(9L, "WECOM:other-corp:1"),
                awaiting(10L, "WECOM:" + CORP + ":606")));
        when(intake.backfillApprovalIdentity(7L, "张三", "研发部")).thenReturn(true, false);
        when(intake.backfillApprovalIdentity(10L, "王五", "研发部"))
                .thenThrow(new IllegalStateException("写入失败"));

        var result = service.runScheduled();

        verify(intake).backfillApprovalIdentity(7L, "张三", "研发部");
        verify(intake).backfillApprovalIdentity(10L, "王五", "研发部");
        verify(intake, never()).backfillApprovalIdentity(eq(8L), any(), any());
        verify(intake, never()).backfillApprovalIdentity(eq(9L), any(), any());
        assertEquals("SUCCESS", mapper.findState(CORP).getLastStatus(), "单条回填出错不影响本轮");
        assertEquals(0, result.failed());
        assertEquals(List.of("605"), detailCalls, "对账不调企微，只读了刚发现的那一张");
        assertTrue(result.message().contains("需求回填 1 条"), result.message());

        // 下一轮（手动同步也做对账）出错的那条会再试。
        clock.advance(31);
        var manual = service.runManual("ops");
        assertFalse(manual.skipped(), manual.message());
        verify(intake, times(2)).backfillApprovalIdentity(10L, "王五", "研发部");
        assertFalse(manual.message().contains("需求回填"), manual.message());
    }

    /** 内存版通讯录：userid → 姓名，部门 id → 名称。 */
    private void directory(Map<String, String> users, Map<String, String> departments) {
        doReturn(users.entrySet().stream().map(entry ->
                        new WecomContactClient.Member(entry.getKey(), entry.getValue(), null, 1, null, List.of())).toList())
                .when(contactClient).members(CORP, "mock-only");
        doReturn(departments.entrySet().stream().map(entry ->
                        new WecomContactClient.Department(Long.parseLong(entry.getKey()), entry.getValue(), 1L, 1)).toList())
                .when(contactClient).departments(CORP, "mock-only");
    }

    /** 通讯录读不到（比如应用没有通讯录查看权限）。 */
    private void directoryDown() {
        doThrow(new IllegalArgumentException("企微应用缺少通讯录查看权限，请联系管理员在企微后台开通"))
                .when(contactClient).members(any(), any());
    }

    private static IntakeRecordEntity awaiting(long id, String externalMessageId) {
        var record = new IntakeRecordEntity();
        record.setId(id);
        record.setExternalMessageId(externalMessageId);
        return record;
    }

    private long historySince() {
        return mapper.findState(CORP).getHistorySince();
    }

    private void stubWecom() {
        when(client.list(any(), any(), any(), anyLong(), anyLong(), nullable(String.class), anyInt()))
                .thenAnswer(call -> {
                    clock.tick();
                    listCalls++;
                    if (listFails) {
                        throw new IllegalArgumentException("企微应用凭据无效，请联系管理员");
                    }
                    String template = call.getArgument(2);
                    long start = call.getArgument(3);
                    long end = call.getArgument(4);
                    String cursor = call.getArgument(5);
                    int size = call.getArgument(6);
                    List<String> codes = remote.getOrDefault(template, Map.of()).entrySet().stream()
                            .filter(entry -> {
                                long time = entry.getValue().path("apply_time").asLong();
                                return time >= start && time <= end;
                            })
                            .map(Map.Entry::getKey).sorted().toList();
                    int from = cursor == null || cursor.isEmpty() ? 0 : Integer.parseInt(cursor);
                    int to = Math.min(codes.size(), from + size);
                    return new WecomApprovalClient.ListPage(new ArrayList<>(codes.subList(from, to)),
                            to < codes.size() ? String.valueOf(to) : null);
                });
        doAnswer(call -> {
            clock.tick();
            String code = call.getArgument(2);
            detailCalls.add(code);
            if (unreadable.contains(code)) {
                throw new IllegalArgumentException("企微审批数据不可用或无权访问，请核对单据和应用权限");
            }
            for (var approvals : remote.values()) {
                if (approvals.containsKey(code)) {
                    return approvals.get(code);
                }
            }
            throw new IllegalArgumentException("企微审批单不存在或无权访问");
        }).when(client).detail(any(), any(), any());
        doAnswer(call -> {
            clock.tick();
            String mediaId = call.getArgument(2);
            downloadCalls.add(mediaId);
            if (oversized.contains(mediaId)) {
                throw new WecomApprovalClient.MediaTooLarge();
            }
            if (undownloadable.contains(mediaId)) {
                throw new IllegalArgumentException("企微附件不存在或已失效");
            }
            // 与真实客户端一致：超过给定上限的字节不下发，按超限报错。
            int maxBytes = call.getArgument(3);
            byte[] content = content(mediaId);
            if (content.length > maxBytes) {
                throw new WecomApprovalClient.TooLarge();
            }
            return new WecomApprovalClient.Download(downloadNames.get(mediaId), "application/pdf", content);
        }).when(client).download(any(), any(), any(), anyInt());
    }

    private void remote(String template, ObjectNode info) {
        remote.computeIfAbsent(template, key -> new LinkedHashMap<>()).put(info.path("sp_no").asString(), info);
    }

    private ObjectNode approval(String template, String code, long applyTime, int status, String... approvers) {
        String[] pairs = new String[approvers.length * 2];
        for (int i = 0; i < approvers.length; i++) {
            pairs[i * 2] = approvers[i];
            pairs[i * 2 + 1] = "1";
        }
        ObjectNode info = json.createObjectNode();
        info.put("sp_no", code).put("sp_status", status).put("sp_name", "研发需求").put("template_id", template)
                .put("apply_time", applyTime);
        info.putObject("applyer").put("userid", "applicant-" + code);
        info.set("sp_record", steps(pairs));
        return info;
    }

    /** 一个审批节点，参数为「审批人，状态」序列。 */
    private ArrayNode steps(String... useridAndStatus) {
        ArrayNode details = json.createArrayNode();
        for (int i = 0; i < useridAndStatus.length; i += 2) {
            ObjectNode detail = details.addObject();
            detail.putObject("approver").put("userid", useridAndStatus[i]);
            detail.put("sp_status", Integer.parseInt(useridAndStatus[i + 1]));
            detail.put("sptime", 0);
        }
        ArrayNode list = json.createArrayNode();
        list.addObject().put("sp_status", 1).set("details", details);
        return list;
    }

    private static WecomApprovalSyncStateEntity state(long since, long covered) {
        WecomApprovalSyncStateEntity state = new WecomApprovalSyncStateEntity();
        state.setCorpId(CORP);
        state.setHistorySince(since);
        state.setHistoryCoveredUntil(covered);
        return state;
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private WecomApprovalRecordEntity row(String code) {
        return mapper.findApproval(CORP, code);
    }

    private List<String> approversOf(String code) {
        return jdbc.queryForList("""
                SELECT ap.userid FROM pm_intake_wecom_approval_approver ap
                  JOIN pm_intake_wecom_approval a ON a.id = ap.approval_id
                 WHERE a.approval_code = ? ORDER BY ap.id
                """, String.class, code);
    }

    private List<Map<String, Object>> approverRows(String code) {
        return jdbc.queryForList("""
                SELECT ap.userid, ap.step_status, ap.node_index FROM pm_intake_wecom_approval_approver ap
                  JOIN pm_intake_wecom_approval a ON a.id = ap.approval_id
                 WHERE a.approval_code = ? ORDER BY ap.id
                """, code);
    }

    /** 可拨动的时钟：stepSeconds 大于 0 时每次企微调用都会过去这么久。 */
    private static final class SettableClock extends Clock {
        private Instant instant = Instant.ofEpochSecond(NOW);
        private long stepSeconds;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }

        void tick() {
            instant = instant.plusSeconds(stepSeconds);
        }

        void advance(long seconds) {
            instant = instant.plusSeconds(seconds);
        }
    }
}
