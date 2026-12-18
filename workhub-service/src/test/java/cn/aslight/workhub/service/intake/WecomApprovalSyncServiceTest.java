package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.model.intake.WecomApprovalSyncStateEntity;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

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

    private final SysConfigService config = mock(SysConfigService.class);
    private final WecomApprovalClient client = mock(WecomApprovalClient.class);
    private final ObjectMapper json = new ObjectMapper();
    private final SettableClock clock = new SettableClock();
    /** 内存版企微：模板 → 单号 → 详情。 */
    private final Map<String, Map<String, ObjectNode>> remote = new HashMap<>();
    private final List<String> detailCalls = new ArrayList<>();
    private final Set<String> unreadable = new HashSet<>();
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
        service = new WecomApprovalSyncService(client, new WecomApprovalAccess(config), mapper, config, transactions,
                json, clock, 0);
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

    /** REQ-47e72fa4 v1.2：每读到一张单的详情，正文（部门、表单字段、审批意见、流程备注、附件文件名）与概要一起入库。 */
    @Test
    void storesTheFormContentTogetherWithTheSummaryAndKeepsMediaIdsOut() {
        when(config.findPlainValue(GROUP, "department.8")).thenReturn("配置里的部门");
        remote("dev", detailed("dev", "910", NOW - DAY, 2));
        ObjectNode unmapped = detailed("dev", "911", NOW - DAY, 2);
        ((ObjectNode) unmapped.path("applyer")).put("partyid", 9);
        remote("dev", unmapped);

        var result = service.runScheduled();

        assertEquals(2, result.created());
        assertEquals(0, result.failed());
        assertEquals(new WecomApproval.Content("配置里的部门",
                List.of(new IntakeStructuredField("需求描述", "做一件事"), new IntakeStructuredField("附件", "需求说明.pdf")),
                List.of("同意，按方案做"), List.of("流程事项"), List.of("需求说明.pdf")),
                WecomApprovalContent.fromJson(row("910").getContentJson()), "部门显示名：配置的映射优先");
        assertEquals("企微里的部门", WecomApprovalContent.fromJson(row("911").getContentJson()).department(),
                "没配映射时用企微给的部门名");
        assertFalse(row("910").getContentJson().contains("MEDIA-ID-1"), "素材标识不落库");
    }

    /** 加正文列之前同步的存量行：摘要没变也要补上正文，计入更新，审批人不重写。 */
    @Test
    void backfillsTheContentOfRowsSyncedBeforeTheColumnExisted() {
        ObjectNode info = detailed("dev", "920", NOW - 5 * DAY, 2);
        remote("dev", info);
        long legacy = seedApproval("920", "DEVELOPMENT", NOW - 5 * DAY, 2, NOW - 25 * HOUR);
        jdbc.update("UPDATE pm_intake_wecom_approval SET detail_hash = ? WHERE id = ?", hashOf(info), legacy);
        seedApprover(legacy, "old-approver");

        var result = service.runScheduled();

        assertEquals(0, result.created());
        assertEquals(1, result.updated());
        assertEquals(0, result.failed());
        assertEquals(List.of("需求说明.pdf"), WecomApprovalContent.fromJson(row("920").getContentJson()).attachments());
        assertEquals(NOW, row("920").getDetailSyncedAt());
        assertEquals(List.of("old-approver"), approversOf("920"), "摘要没变只补正文，审批人不重写");
        assertEquals(1, Collections.frequency(detailCalls, "920"));

        // 正文已有、摘要没变：24 小时内不再重读
        clock.advance(HOUR);
        service.runScheduled();
        assertEquals(1, Collections.frequency(detailCalls, "920"));

        // 单据后来有变化（多了流程备注）：正文随概要一起更新，审批人重写
        info.putArray("comments").addObject().put("commentcontent", "补充说明");
        clock.advance(25 * HOUR);
        var changed = service.runScheduled();
        assertEquals(1, changed.updated());
        assertEquals(List.of("补充说明"), WecomApprovalContent.fromJson(row("920").getContentJson()).comments());
        assertEquals(List.of("u1"), approversOf("920"));
    }

    /** 正文解析失败不丢概要、不猜内容：正文留空并记一次失败，满 24 小时按「正文未入库」重读。 */
    @Test
    void keepsTheSummaryWhenTheContentIsNotParsableAndRetriesOnceADay() {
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

        clock.advance(HOUR);
        assertEquals(0, service.runScheduled().failed(), "刚读过，本轮不重读");
        assertEquals(1, Collections.frequency(detailCalls, "930"));

        clock.advance(25 * HOUR);
        assertEquals(1, service.runScheduled().failed(), "满 24 小时重读一次，仍失败");
        assertNull(row("930").getContentJson());
        assertEquals(2, Collections.frequency(detailCalls, "930"));

        // 企微侧数据恢复正常后补上
        files.putArray("files").addObject().put("file_id", "MEDIA-ID-1").put("file_name", "需求说明.pdf");
        clock.advance(25 * HOUR);
        var recovered = service.runScheduled();
        assertEquals(0, recovered.failed());
        assertEquals(List.of("需求说明.pdf"), WecomApprovalContent.fromJson(row("930").getContentJson()).attachments());
    }

    /** 带表单字段、附件、审批意见和流程备注的企微详情，部门取企微给的 party_name。 */
    private ObjectNode detailed(String template, String code, long applyTime, int status) {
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
        file.putObject("value").putArray("files").addObject().put("file_id", "MEDIA-ID-1").put("file_name", "需求说明.pdf");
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
