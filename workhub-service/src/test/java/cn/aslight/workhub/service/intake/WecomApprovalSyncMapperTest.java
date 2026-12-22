package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.intake.WecomApprovalSyncStateEntity;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-1a5980f6：同步表 Mapper 的生产 SQL 在真实迁移脚本建出的表上跑。 */
class WecomApprovalSyncMapperTest extends WecomApprovalSyncTestBase {
    private static final long DAY = 86400;
    private static final long HOUR = 3600;

    @Test
    void runsRealMigrationScriptAndCreatesThreeTablesPlusTheContentColumn() {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES
                 WHERE UPPER(TABLE_NAME) IN ('PM_INTAKE_WECOM_APPROVAL', 'PM_INTAKE_WECOM_APPROVAL_APPROVER',
                                             'PM_INTAKE_WECOM_APPROVAL_SYNC_STATE')
                """, Integer.class);
        assertEquals(3, count);
        // REQ-47e72fa4 v1.2：正文列由增量迁移追加，且允许为空（存量行没有正文）
        assertEquals("YES", jdbc.queryForObject("""
                SELECT IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS
                 WHERE UPPER(TABLE_NAME) = 'PM_INTAKE_WECOM_APPROVAL' AND UPPER(COLUMN_NAME) = 'CONTENT_JSON'
                """, String.class));
        // REQ-47e72fa4 v1.3：同步状态列不允许为空，存量行取默认值 0（待补读）
        assertEquals("NO", jdbc.queryForObject("""
                SELECT IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS
                 WHERE UPPER(TABLE_NAME) = 'PM_INTAKE_WECOM_APPROVAL' AND UPPER(COLUMN_NAME) = 'CONTENT_STATUS'
                """, String.class));
        jdbc.update("INSERT INTO pm_intake_wecom_approval (corp_id, approval_code, template_id, template_type, template_name, "
                + "apply_time, status, detail_hash, detail_synced_at) VALUES ('c', '1', 't', 'DEVELOPMENT', 'n', 1, 2, 'h', 1)");
        assertEquals(0, jdbc.queryForObject("SELECT content_status FROM pm_intake_wecom_approval", Integer.class),
                "不写这一列时取默认值 0，存量行因此都是待补读");
    }

    /** 真实库里 pm_intake_record 与同步表的排序规则不同，两列直接等值比较会报 1267（H2 测不出来），收录判定必须按字节比。 */
    @Test
    void importedCheckComparesBytesNotCollatedColumns() {
        String imported = WecomApprovalSyncMapper.IMPORTED;
        assertTrue(imported.contains("HEX(r.approval_code) = HEX(a.approval_code)"));
        assertTrue(imported.contains("HEX(r.external_message_id) = HEX(CONCAT('WECOM:', a.corp_id, ':', a.approval_code))"));
        assertFalse(imported.contains("r.approval_code = a.approval_code"));
        assertFalse(imported.contains("r.external_message_id = CONCAT"));
    }

    @Test
    void insertsOncePerCorpAndCodeAndUpdatesInPlace() {
        long id = seedApproval("001", "DEVELOPMENT", NOW, 1, NOW);
        var row = mapper.findApproval(CORP, "001");
        assertEquals(id, row.getId());
        assertEquals(CORP, row.getCorpId());
        assertEquals("tpl-DEVELOPMENT", row.getTemplateId());
        assertEquals("模板DEVELOPMENT", row.getTemplateName());
        assertEquals(NOW, row.getApplyTime());
        assertEquals(1, row.getStatus());
        assertEquals("申请人001", row.getApplicantName());
        assertEquals("hash-001", row.getDetailHash());
        assertEquals(NOW, row.getDetailSyncedAt());
        assertNull(row.getContentJson(), "加正文列之前同步的存量行没有正文");

        row.setStatus(2);
        row.setContentJson("{\"department\":\"研发部\"}");
        assertEquals(1, mapper.updateApproval(row));
        assertEquals(2, mapper.findApproval(CORP, "001").getStatus());
        assertEquals("{\"department\":\"研发部\"}", mapper.findApproval(CORP, "001").getContentJson());
        assertEquals(1, mapper.touchApproval(id, NOW + 5));
        assertEquals(NOW + 5, mapper.findApproval(CORP, "001").getDetailSyncedAt());
        assertEquals("{\"department\":\"研发部\"}", mapper.findApproval(CORP, "001").getContentJson(), "只推进读取时间不动正文");
        assertEquals(1, mapper.fillContent(id, NOW + 10, "{\"department\":\"新部门\"}", 3));
        assertEquals(NOW + 10, mapper.findApproval(CORP, "001").getDetailSyncedAt());
        assertEquals("{\"department\":\"新部门\"}", mapper.findApproval(CORP, "001").getContentJson());
        assertEquals(3, mapper.findApproval(CORP, "001").getContentStatus());
        assertEquals(2, mapper.findApproval(CORP, "001").getStatus(), "补正文不动概要");
        // REQ-47e72fa4 v1.3：附件逐个入库后只记进度，读取时间不动
        assertEquals(1, mapper.updateContent(id, "{\"department\":\"又变了\"}", 1));
        assertEquals(NOW + 10, mapper.findApproval(CORP, "001").getDetailSyncedAt());
        assertEquals("{\"department\":\"又变了\"}", mapper.findById(id).getContentJson());
        assertEquals(1, mapper.findById(id).getContentStatus());
        assertNull(mapper.findById(-1L));

        assertThrows(DuplicateKeyException.class, () -> seedApproval("001", "OPERATIONS", NOW, 1, NOW),
                "同一企业的同一审批编号只能有一行");
        assertNull(mapper.findApproval("other-corp", "001"));
    }

    @Test
    void searchFiltersSortsAndPaginates() {
        long a = seedApproval("A", "DEVELOPMENT", NOW - 100, 1, NOW);
        long b = seedApproval("B", "DEVELOPMENT", NOW - 200, 2, NOW);
        long c = seedApproval("C", "OPERATIONS", NOW - 300, 1, NOW);
        long d = seedApproval("D", "DEVELOPMENT", NOW - 100, 2, NOW);
        seedApproval("E", "DEVELOPMENT", NOW - 400, 3, NOW);
        seedApproval("F", "DEVELOPMENT", NOW - 1000, 1, NOW);
        seedApprover(a, "u1");
        seedApprover(a, "u2");
        seedApprover(b, "u1");
        seedApprover(c, "u2");
        seedApprover(d, "u3");
        // 来源键命中（即使该行已删除）或审批编号命中且未删除，都算已收录。
        seedIntake("WECOM:" + CORP + ":B", "legacy-B", 1);
        seedIntake(null, "C", 0);
        var all = List.of("DEVELOPMENT", "OPERATIONS");

        var page = mapper.search(CORP, all, NOW - 350, NOW, null, null, null, null, 10);
        assertEquals(List.of("D", "A", "B", "C"), page.stream().map(row -> row.approvalCode()).toList(),
                "提单时间倒序，同一时间 id 大的在前；已驳回和时间范围外的不返回");
        assertEquals(List.of(false, false, true, true), page.stream().map(row -> row.alreadyImported()).toList());
        assertEquals("模板OPERATIONS", page.get(3).templateName());
        assertEquals("申请人C", page.get(3).applicantName());
        assertEquals(1, page.get(3).status());
        assertEquals(NOW - 300, page.get(3).applyTime());

        assertEquals(List.of("D", "A", "B"), codes(mapper.search(CORP, List.of("DEVELOPMENT"), NOW - 350, NOW,
                null, null, null, null, 10)));
        assertEquals(List.of("D", "A", "B", "C"), codes(mapper.search(CORP, all, NOW - 300, NOW - 100,
                null, null, null, null, 10)), "起止时间两端都包含");
        assertEquals(List.of("B"), codes(mapper.search(CORP, all, NOW - 200, NOW - 200, null, null, null, null, 10)));

        assertEquals(List.of("A", "B"), codes(mapper.search(CORP, all, NOW - 350, NOW, "u1", null, null, null, 10)));
        assertEquals(List.of("A", "C"), codes(mapper.search(CORP, all, NOW - 350, NOW, "u2", null, null, null, 10)));
        assertEquals(List.of("D"), codes(mapper.search(CORP, all, NOW - 350, NOW, "u3", null, null, null, 10)));
        assertTrue(mapper.search(CORP, all, NOW - 350, NOW, "nobody", null, null, null, 10).isEmpty());

        assertEquals(List.of("D", "A"), codes(mapper.search(CORP, all, NOW - 350, NOW, null, false, null, null, 10)));
        assertEquals(List.of("B", "C"), codes(mapper.search(CORP, all, NOW - 350, NOW, null, true, null, null, 10)));

        var first = mapper.search(CORP, all, NOW - 350, NOW, null, null, null, null, 2);
        assertEquals(List.of("D", "A"), codes(first));
        assertEquals(List.of("B", "C"), codes(mapper.search(CORP, all, NOW - 350, NOW, null, null,
                first.get(1).applyTime(), a, 10)), "游标取上一页最后一行，之后的不重复返回");
    }

    @Test
    void countApproversCountsDistinctApprovalsInRange() {
        long a = seedApproval("A", "DEVELOPMENT", NOW - 100, 1, NOW);
        long b = seedApproval("B", "DEVELOPMENT", NOW - 200, 2, NOW);
        long c = seedApproval("C", "OPERATIONS", NOW - 300, 1, NOW);
        seedApproval("E", "DEVELOPMENT", NOW - 400, 3, NOW);
        seedApprover(a, "u1");
        seedApprover(a, "u2");
        seedApprover(b, "u1");
        seedApprover(c, "u2");
        seedApprover(c, "u1");
        seedApprover(mapper.findApproval(CORP, "E").getId(), "u1");

        var counts = mapper.countApprovers(CORP, List.of("DEVELOPMENT", "OPERATIONS"), NOW - 350, NOW, 50);
        assertEquals(List.of("u1", "u2"), counts.stream().map(row -> row.userid()).toList());
        assertEquals(List.of(3L, 2L), counts.stream().map(row -> row.count()).toList());
        assertEquals(List.of("u1", "u2"), mapper.countApprovers(CORP, List.of("DEVELOPMENT"), NOW - 350, NOW, 50)
                .stream().map(row -> row.userid()).toList(), "只算研发需求模板里审批中、已通过的单");
    }

    @Test
    void refreshCandidatesFollowAgeRulesOldestReadFirst() {
        String dev = "DEVELOPMENT";
        long r1 = seedSyncedApproval("R1", dev, NOW - 10 * DAY, 1, NOW - 60);
        seedSyncedApproval("R2", dev, NOW - 40 * DAY, 1, NOW - 2 * HOUR);
        long r3 = seedSyncedApproval("R3", dev, NOW - 40 * DAY, 1, NOW - 30 * HOUR);
        seedSyncedApproval("R4", dev, NOW - 10 * DAY, 2, NOW - 2 * HOUR);
        long r5 = seedSyncedApproval("R5", dev, NOW - 10 * DAY, 2, NOW - 25 * HOUR);
        seedSyncedApproval("R6", dev, NOW - 40 * DAY, 2, NOW - 100 * HOUR);
        long r7 = seedSyncedApproval("R7", dev, NOW - 60 * DAY, 1, NOW - 30 * HOUR);
        seedSyncedApproval("R8", "RETIRED", NOW - DAY, 1, NOW - 100 * HOUR);

        List<Long> expected = List.of(r3, r7, r5, r1);
        assertEquals(expected, candidates(dev, 200),
                "审批中 30 天内每轮读；其余近 31 天的超过 24 小时读；已结束且超过 31 天、未启用模板的不读");
        assertEquals(expected.subList(0, 2), candidates(dev, 2), "受数量上限约束");
    }

    /**
     * REQ-47e72fa4 v1.3：正文或附件还没按当前口径同步的行（状态 0）不限时间与状态立即补读；
     * 有附件同步失败的（状态 3）满 1 小时再试；重试用完的（状态 4）与模板未启用的不读。
     */
    @Test
    void refreshCandidatesBackfillPendingRowsAtOnceAndRetryFailedAttachmentsAfterAnHour() {
        String dev = "DEVELOPMENT";
        long justSynced = seedApproval("P1", dev, NOW - 300 * DAY, 2, NOW - 60);
        seedApproval("P2", "RETIRED", NOW - DAY, 2, NOW - 100 * HOUR);
        long retryable = seedApproval("P3", dev, NOW - 300 * DAY, 2, NOW - 2 * HOUR, SYNCED_CONTENT,
                WecomApproval.ContentStatus.PARTIAL.code);
        seedApproval("P4", dev, NOW - 5 * DAY, 2, NOW - 30 * 60, SYNCED_CONTENT, WecomApproval.ContentStatus.PARTIAL.code);
        seedApproval("P5", dev, NOW - 300 * DAY, 2, NOW - 100 * HOUR, SYNCED_CONTENT,
                WecomApproval.ContentStatus.INCOMPLETE.code);
        long unparsable = seedApproval("P6", dev, NOW - 300 * DAY, 2, NOW - 100 * HOUR, SYNCED_CONTENT,
                WecomApproval.ContentStatus.FAILED.code);
        seedApproval("P7", dev, NOW - 300 * DAY, 2, NOW - HOUR, SYNCED_CONTENT, WecomApproval.ContentStatus.FAILED.code);

        assertEquals(List.of(unparsable, retryable, justSynced), candidates(dev, 200),
                "刚读过的待补读行也立即补，上次读得最早的排前面；解析失败的满一天再读；"
                        + "失败未满 1 小时、重试用完的都不补");
    }

    /**
     * REQ-c90e9b73：提出人还是待核实的行每天重读一次，不看状态和提单时间；刚读过不到一天的不读；
     * 提出人已经解析出来的不读；审批中的照旧每轮读。
     */
    @Test
    void refreshCandidatesRereadUnresolvedApplicantsOnceADay() {
        String dev = "DEVELOPMENT";
        long stale = seedSyncedApproval("U1", dev, NOW - 100 * DAY, 2, NOW - 2 * DAY);
        seedSyncedApproval("U2", dev, NOW - 100 * DAY, 2, NOW - HOUR);
        seedSyncedApproval("U3", dev, NOW - 100 * DAY, 2, NOW - 2 * DAY);
        long inflight = seedSyncedApproval("U4", dev, NOW - 10 * DAY, 1, NOW - 60);
        jdbc.update("UPDATE pm_intake_wecom_approval SET applicant_name = ? WHERE approval_code IN ('U1', 'U2', 'U4')",
                WecomApprovalParser.UNVERIFIED);

        assertEquals(List.of(stale, inflight), candidates(dev, 200),
                "待核实的行上次读取超过一天才读，上次读得早的排前面；刚读过的、提出人已解析的不读；审批中的照旧每轮读");
    }

    /** REQ-c90e9b73：只重写提出人、正文和读取时间；详情摘要、概要、审批人都不动。 */
    @Test
    void updateIdentityRewritesApplicantAndContentOnly() {
        long id = seedApproval("I1", "DEVELOPMENT", NOW - 5 * DAY, 2, NOW);
        seedApprover(id, "u1");
        String content = "{\"department\":\"研发部\",\"fields\":[],\"opinions\":[],\"comments\":[],\"attachments\":[]}";

        assertEquals(1, mapper.updateIdentity(id, "张三", content, WecomApproval.ContentStatus.SYNCED.code, NOW + 10));

        var row = mapper.findById(id);
        assertEquals("张三", row.getApplicantName());
        assertEquals("研发部", WecomApprovalContent.fromJson(row.getContentJson()).department());
        assertEquals(WecomApproval.ContentStatus.SYNCED.code, row.getContentStatus());
        assertEquals(NOW + 10, row.getDetailSyncedAt());
        assertEquals("hash-I1", row.getDetailHash(), "详情摘要没变");
        assertEquals(2, row.getStatus());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pm_intake_wecom_approval_approver WHERE approval_id = ?", Long.class, id),
                "审批人不重写");
        assertEquals(0, mapper.updateIdentity(-1L, "张三", content, 1, NOW));
    }

    private List<Long> candidates(String type, int limit) {
        return mapper.findRefreshCandidates(CORP, List.of(type), NOW - 30 * DAY, NOW - 31 * DAY, NOW - 24 * HOUR,
                NOW - WecomApprovalSyncService.CONTENT_RETRY_SECONDS, WecomApprovalParser.UNVERIFIED, limit).stream()
                .map(row -> row.getId()).toList();
    }

    @Test
    void leaseIsExclusiveRenewableByOwnerAndExpires() {
        var state = newState();
        mapper.insertState(state);
        assertEquals(state.getId(), mapper.findState(CORP).getId());
        assertEquals(NOW - 365 * DAY, mapper.findState(CORP).getHistorySince());
        assertNull(mapper.findState(CORP).getLeaseOwner());
        assertThrows(DuplicateKeyException.class, () -> mapper.insertState(newState()), "每个企业只有一行状态");

        assertEquals(1, mapper.acquireLease(CORP, "owner-a", NOW + 90, NOW));
        assertEquals("owner-a", mapper.findState(CORP).getLeaseOwner());
        assertEquals(NOW + 90, mapper.findState(CORP).getLeaseUntil());
        assertEquals(0, mapper.acquireLease(CORP, "owner-b", NOW + 90, NOW + 10), "未过期的租约不能被抢");
        assertEquals(0, mapper.renewLease(CORP, "owner-b", NOW + 300), "只有所有者能续租");
        assertEquals(1, mapper.renewLease(CORP, "owner-a", NOW + 200));
        assertEquals(1, mapper.acquireLease(CORP, "owner-b", NOW + 90, NOW + 200), "到期后可以被抢");
        assertEquals(0, mapper.releaseLease(CORP, "owner-a"), "非所有者不能释放");
        assertEquals(1, mapper.releaseLease(CORP, "owner-b"));
        assertNull(mapper.findState(CORP).getLeaseOwner());
        assertEquals(1, mapper.acquireLease(CORP, "owner-c", NOW + 90, NOW));
    }

    @Test
    void stateRecordsHistoryAndRunResult() {
        var state = newState();
        mapper.insertState(state);
        state.setHistorySince(0L);
        state.setHistoryCoveredUntil(NOW - DAY);
        assertEquals(1, mapper.updateHistory(state));
        assertEquals(0L, mapper.findState(CORP).getHistorySince());
        assertEquals(NOW - DAY, mapper.findState(CORP).getHistoryCoveredUntil());
        assertEquals(1, mapper.markStarted(CORP, NOW));
        assertEquals(NOW, mapper.findState(CORP).getLastStartedAt());
        assertEquals(1, mapper.finishRun(CORP, NOW + 3, "SUCCESS", "新增 1，更新 2"));
        var saved = mapper.findState(CORP);
        assertEquals(NOW + 3, saved.getLastFinishedAt());
        assertEquals("SUCCESS", saved.getLastStatus());
        assertEquals("新增 1，更新 2", saved.getLastMessage());
        assertNull(mapper.findState("other-corp"));
    }

    @Test
    void resolvesWecomAccountAndDisplayNamesFromUsers() {
        seedUser("shihao", "石浩", "u1");
        seedUser("zhangsan", "张三", "u2");
        seedUser("lisi", "李四", null);

        assertEquals("u1", mapper.findWecomUserid("shihao"));
        assertNull(mapper.findWecomUserid("lisi"));
        assertNull(mapper.findWecomUserid("nobody"));

        var users = mapper.findWecomUsers(List.of("u2", "u1", "u9"));
        assertEquals(List.of("u1", "u2"), users.stream().map(row -> row.userid()).toList());
        assertEquals("石浩", users.get(0).displayName());
        assertEquals("shihao", users.get(0).userName());
    }

    @Test
    void existingCodesAreLookedUpInOneQuery() {
        seedApproval("A", "DEVELOPMENT", NOW, 1, NOW);
        seedApproval("C", "OPERATIONS", NOW, 1, NOW);
        assertEquals(List.of("A", "C"), mapper.findExistingCodes(CORP, List.of("X", "A", "C")));
    }

    private WecomApprovalSyncStateEntity newState() {
        var state = new WecomApprovalSyncStateEntity();
        state.setCorpId(CORP);
        state.setHistorySince(NOW - 365 * DAY);
        state.setHistoryCoveredUntil(NOW);
        return state;
    }

    private static List<String> codes(List<cn.aslight.workhub.model.intake.WecomApproval.Stored> rows) {
        return rows.stream().map(cn.aslight.workhub.model.intake.WecomApproval.Stored::approvalCode).toList();
    }
}
