package cn.aslight.workhub.service.ops.patrol;

import cn.aslight.workhub.model.ops.PatrolConfigOptions;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.PatrolCheckRequest;
import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.service.ops.signal.PatrolSignalTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 应检清单的维护（REQ-8537152e，T-10）：新增、修改、确认回流的提议、删除、列表筛选与校验；每次修改写审计。
 * 业务线选项沿用信号配置的：BL000012 有 PROD、TEST，BL000001 只有 PROD。
 */
class PatrolCheckServiceTest extends PatrolSignalTestBase {
    private PatrolCheckService service;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void service() {
        service = new PatrolCheckService(requiredCheckMapper, roster, audit, json);
    }

    private static PatrolCheckRequest request(String line, String environment, String code, String severity, Boolean enabled) {
        return new PatrolCheckRequest(line, environment, code, "XXLJOB", "检查定时任务是否有失败", "{\"window\":\"1h\"}",
                "截图执行器日志", severity, enabled, 20, "上线后必查");
    }

    @Test
    void createNormalizesTheCodeAndEnvironmentAndAuditsTheNewRow() {
        PatrolRequiredCheckEntity created = service.create(request(LINE, "prod", "xxl_job_failed", "p2", null), "admin");

        assertEquals("PROD", created.getEnvironmentCode());
        assertEquals("XXL_JOB_FAILED", created.getCheckCode());
        assertEquals("P2", created.getDefaultSeverity());
        assertEquals("XXLJOB", created.getCategory());
        assertEquals("{\"window\":\"1h\"}", created.getParamsJson(), "参数存紧凑形式的 JSON 对象");
        assertEquals("截图执行器日志", created.getEvidenceRequirement());
        assertEquals(20, created.getSortOrder());
        assertEquals("上线后必查", created.getRemark());
        assertTrue(created.getEnabled(), "没指定时默认启用");
        assertEquals("MANUAL", created.getOrigin());
        assertEquals("admin", created.getCreatedBy());
        assertNull(created.getSourceTicketId());
        assertEquals("XXL_JOB_FAILED", requiredCheckMapper.findById(created.getId()).getCheckCode(), "返回的就是落库的那一行");
        verify(audit).operation(eq("admin"), eq("ops:system-alert:manage"), eq("CREATE"), eq("PATROL_REQUIRED_CHECK"),
                eq(String.valueOf(created.getId())), isNull(), anyString(), eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void createRejectsBadCodesLevelsAndUnknownLines() {
        assertThrows(IllegalArgumentException.class, () -> service.create(request(LINE, ENV, "has-dash", "P1", null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.create(request(LINE, ENV, "1STARTS_WITH_DIGIT", "P1", null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.create(request(LINE, ENV, "TOO_LOW", "P4", null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.create(request(LINE, "UAT", "XXL_JOB", "P1", null), "admin"),
                "环境不在这条业务线支持的范围里");
        assertThrows(IllegalArgumentException.class, () -> service.create(request("BL000099", ENV, "XXL_JOB", "P1", null), "admin"),
                "业务线不存在或已停用");
        assertThrows(IllegalArgumentException.class, () -> service.create(request(LINE, ENV, "", "P1", null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.create(
                new PatrolCheckRequest(LINE, ENV, "XXL_JOB", "XXLJOB", "  ", null, null, "P1", null, null, null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.create(
                new PatrolCheckRequest(LINE, ENV, "XXL_JOB", "XXLJOB", "检查", "window=1h", null, "P1", null, null, null), "admin"),
                "参数须是 JSON 对象");
        assertThrows(IllegalArgumentException.class, () -> service.create(
                new PatrolCheckRequest(LINE, ENV, "XXL_JOB", "XXLJOB", "检查", "[\"1h\"]", null, "P1", null, null, null), "admin"));
        assertEquals(0, count("ops_patrol_required_check"));
        verify(audit, never()).operation(anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void paramsAreStoredCompactAndMayBeCleared() {
        PatrolRequiredCheckEntity created = service.create(
                new PatrolCheckRequest(LINE, ENV, "SLOW_SQL", "LOG", "慢 SQL", "{  \"top\" : 10 , \"sort\" : \"cost\"  }", null, "P2", true, 0, null), "admin");
        assertEquals("{\"top\":10,\"sort\":\"cost\"}", created.getParamsJson());

        PatrolRequiredCheckEntity updated = service.update(created.getId(),
                new PatrolCheckRequest(LINE, ENV, "SLOW_SQL", "LOG", "慢 SQL", "   ", null, "P2", true, 0, null), "admin");
        assertNull(updated.getParamsJson(), "清空参数");
    }

    @Test
    void theSameCodeIsAllowedInAnotherEnvironmentButNotTwiceInOne() {
        service.create(request(LINE, ENV, "XXL_JOB", "P1", null), "admin");
        service.create(request(LINE, "TEST", "XXL_JOB", "P1", null), "admin");

        assertThrows(IllegalArgumentException.class, () -> service.create(request(LINE, ENV, "xxl_job", "P1", null), "admin"),
                "编号不分大小写，同一业务线同一环境下不能重复");
    }

    @Test
    void updateChangesTheContentAndMayMoveTheCheckToAnotherScope() {
        PatrolRequiredCheckEntity created = service.create(request(LINE, ENV, "XXL_JOB", "P1", null), "admin");

        PatrolRequiredCheckEntity moved = service.update(created.getId(), request(OTHER_LINE, "PROD", "RENAMED", "P0", false), "ops");

        assertEquals(OTHER_LINE, moved.getBusinessLineCode(), "业务线、环境与编号可以改");
        assertEquals(ENV, moved.getEnvironmentCode());
        assertEquals("RENAMED", moved.getCheckCode());
        assertEquals("P0", moved.getDefaultSeverity());
        assertFalse(moved.getEnabled());
        assertEquals("ops", moved.getUpdatedBy());
        assertEquals("MANUAL", moved.getOrigin(), "来源不变");
        assertEquals(created.getId(), moved.getId(), "还是原来那一条记录");
        assertNull(requiredCheckMapper.find(LINE, ENV, "XXL_JOB"), "原来位置的检查项不在了");
        assertEquals(moved.getId(), requiredCheckMapper.find(OTHER_LINE, ENV, "RENAMED").getId());
        assertEquals(1, count("ops_patrol_required_check"));
        verify(audit).operation(eq("ops"), eq("ops:system-alert:manage"), eq("UPDATE"), eq("PATROL_REQUIRED_CHECK"),
                eq(String.valueOf(created.getId())), anyString(), anyString(), eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void anUpdateToAnotherScopeOrCodeIsCheckedLikeACreate() {
        PatrolRequiredCheckEntity created = service.create(request(LINE, ENV, "XXL_JOB", "P1", null), "admin");
        service.create(request(LINE, "TEST", "XXL_JOB", "P1", null), "admin");

        assertEquals("该业务线在该环境下已有这个检查项", assertThrows(IllegalArgumentException.class, () -> service.update(created.getId(),
                request(LINE, "test", "XXL_JOB", "P1", null), "admin")).getMessage(), "改成与另一个检查项的范围与编号都相同");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.update(created.getId(),
                request(LINE, "UAT", "XXL_JOB", "P1", null), "admin")).getMessage().contains("环境不在该业务线支持的范围里"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.update(created.getId(),
                request("BL000099", ENV, "XXL_JOB", "P1", null), "admin")).getMessage().contains("业务线不存在或已停用"));
        assertThrows(IllegalArgumentException.class, () -> service.update(created.getId(),
                request(LINE, ENV, "has-dash", "P1", null), "admin"), "改了编号就按写法校验");
        assertEquals("XXL_JOB", requiredCheckMapper.findById(created.getId()).getCheckCode(), "被拒绝的修改没有落库");
        assertEquals(2, count("ops_patrol_required_check"));
    }

    @Test
    void aCheckOnADisabledLineStaysEditableAsLongAsItsScopeAndCodeAreNotChanged() {
        PatrolRequiredCheckEntity created = service.create(request(LINE, ENV, "XXL_JOB", "P1", null), "admin");
        // 检查项建好后这条业务线停用了：启用的业务线里不再有它
        when(roster.businessLines()).thenReturn(List.of(new PatrolConfigOptions.BusinessLineOption(OTHER_LINE, "测试线二", List.of("PROD"))));

        PatrolRequiredCheckEntity edited = service.update(created.getId(), request(LINE, ENV, "XXL_JOB", "P0", true), "ops");

        assertEquals("P0", edited.getDefaultSeverity(), "范围与编号没改：不校验业务线是否仍启用，内容照常能改");
        assertTrue(edited.getEnabled());

        PatrolRequiredCheckEntity renamed = service.update(created.getId(), request(LINE, ENV, "RENAMED", "P0", true), "ops");
        assertEquals("RENAMED", renamed.getCheckCode(), "改编号只校验写法与唯一，业务线停用了也能改");
        assertEquals("ops", renamed.getUpdatedBy());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.update(created.getId(),
                request(LINE, "TEST", "RENAMED", "P0", true), "ops")).getMessage().contains("业务线不存在或已停用"),
                "改了环境就要校验范围：停用的业务线不行");
    }

    @Test
    void confirmEnablesAProposalFromAClosedTicket() {
        PatrolRequiredCheckEntity proposal = service.propose(LINE, ENV, "SIGN_VERIFY", "LOG", "签名核验", null, null, "P1", 88L, "boss-1");
        assertFalse(proposal.getEnabled(), "回流来的提议默认停用，不计入缺项");
        assertEquals("INCIDENT", proposal.getOrigin());
        assertEquals(88L, proposal.getSourceTicketId());
        assertEquals("boss-1", proposal.getProposedBy());
        assertEquals(List.of(proposal.getId()), service.list(null, null, true).stream().map(PatrolRequiredCheckEntity::getId).toList(),
                "待确认的提议单独可查");
        assertEquals(1, service.list(LINE, ENV, false).size());

        PatrolRequiredCheckEntity confirmed = service.confirm(proposal.getId(), "admin");

        assertTrue(confirmed.getEnabled(), "确认后启用，之后的巡检任务把它计入应检清单");
        assertEquals("admin", confirmed.getUpdatedBy());
        assertEquals(List.of(), service.list(null, null, true), "确认后不再出现在待确认里");
        assertEquals("SIGN_VERIFY", requiredCheckMapper.listEnabled(LINE, ENV).getFirst().getCheckCode());
        verify(audit).operation(eq("admin"), eq("ops:system-alert:manage"), eq("CONFIRM"), eq("PATROL_REQUIRED_CHECK"),
                eq(String.valueOf(proposal.getId())), anyString(), anyString(), eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void deleteRemovesTheRowAndKeepsItInTheAudit() {
        PatrolRequiredCheckEntity created = service.create(request(LINE, ENV, "XXL_JOB", "P1", null), "admin");

        service.delete(created.getId(), "admin");

        assertNull(requiredCheckMapper.findById(created.getId()));
        verify(audit).operation(eq("admin"), eq("ops:system-alert:manage"), eq("DELETE"), eq("PATROL_REQUIRED_CHECK"),
                eq(String.valueOf(created.getId())), anyString(), anyString(), eq("SUCCESS"), isNull(), isNull());
        assertThrows(IllegalArgumentException.class, () -> service.get(created.getId()));
    }

    @Test
    void theAuditKeepsTheWholeRowAsStored() {
        service.create(request(LINE, ENV, "XXL_JOB", "P1", null), "admin");

        verify(audit).operation(eq("admin"), anyString(), eq("CREATE"), any(), any(), isNull(), eq(mapper.writeValueAsString(
                service.get(requiredCheckMapper.find(LINE, ENV, "XXL_JOB").getId()))), eq("SUCCESS"), isNull(), isNull());
    }

    // ---- v1.4：全部业务线、全部环境与四档回退 ----

    @Test
    void theChecklistOfTheLineReplacesTheSharedOneAndOtherwiseTheSharedOneApplies() {
        assertEquals(List.of(), codes(service.resolveEnabled(LINE, ENV)), "哪里都没配过返回空");
        requiredCheck("*", "", "GLOBAL_A", true);
        requiredCheck("*", ENV, "GLOBAL_PROD", true);
        requiredCheck(OTHER_LINE, "", "OTHER", true);
        assertEquals(List.of("GLOBAL_PROD"), codes(service.resolveEnabled(LINE, ENV)), "四档里最具体的是全部业务线的生产环境");
        assertEquals(List.of("GLOBAL_A"), codes(service.resolveEnabled(LINE, "TEST")));

        PatrolRequiredCheckEntity own = requiredCheck(LINE, "", "LINE_ONLY", false);
        assertEquals(List.of(), codes(service.resolveEnabled(LINE, ENV)), "业务线自己配过就只用它那一份：哪怕全部停用，也不回退到全部业务线");
        assertEquals(List.of(), codes(service.resolveEnabled(LINE, "TEST")));
        assertEquals(List.of("OTHER"), codes(service.resolveEnabled(OTHER_LINE, ENV)));

        service.confirm(own.getId(), "admin");
        assertEquals(List.of("LINE_ONLY"), codes(service.resolveEnabled(LINE, ENV)));
        requiredCheck(LINE, ENV, "LINE_PROD", true);
        assertEquals(List.of("LINE_PROD"), codes(service.resolveEnabled(LINE, ENV)), "业务线的生产环境那一份优先于它的全部环境");
        assertEquals(List.of("LINE_ONLY"), codes(service.resolveEnabled(LINE, "TEST")));
        assertEquals(List.of("GLOBAL_A"), codes(service.resolveEnabled("BL000099", "UAT")), "没配过的业务线与环境被全部业务线那份覆盖到");
    }

    @Test
    void allBusinessLinesAndAllEnvironmentsAreAllowedScopes() {
        PatrolRequiredCheckEntity shared = service.create(request("*", "", "XXL_JOB", "P1", null), "admin");
        assertEquals("*", shared.getBusinessLineCode());
        assertEquals("", shared.getEnvironmentCode());
        assertEquals("", service.create(request(LINE, null, "SLOW_SQL", "P1", null), "admin").getEnvironmentCode(), "具体业务线可以选全部环境");
        assertEquals("全部业务线在该环境下已有这个检查项", assertThrows(IllegalArgumentException.class,
                () -> service.create(request("*", "", "xxl_job", "P1", null), "admin")).getMessage());
        assertNotNull(service.create(request("*", "UAT", "UAT_ONLY", "P1", null), "admin"), "全部业务线不绑定某一条业务线支持的环境");
        assertEquals(3, count("ops_patrol_required_check"));
    }

    @Test
    void aProposalLandsInTheChecklistThatIsInEffectAndNeverShadowsIt() {
        // 哪里都没配过：落在工单所在的业务线与环境
        PatrolRequiredCheckEntity fresh = service.propose(OTHER_LINE, "PROD", "SIGN_VERIFY_3", "LOG", "签名核验 3", null, null, "P1", 91L,
                "boss-1");
        assertEquals(OTHER_LINE, fresh.getBusinessLineCode());
        assertEquals("PROD", fresh.getEnvironmentCode());

        PatrolRequiredCheckEntity shared = requiredCheck("*", "", "XXL_JOB", true);

        // 这条线自己没有清单，用的是全部业务线那一份：提议落进那一份，不在业务线下另起一份把它盖掉
        PatrolRequiredCheckEntity proposal = service.propose(LINE, ENV, "SIGN_VERIFY", "LOG", "签名核验", null, null, "P1", 88L, "boss-1");
        assertEquals("*", proposal.getBusinessLineCode());
        assertEquals("", proposal.getEnvironmentCode());
        assertEquals(proposal.getId(), service.propose(LINE, ENV, "SIGN_VERIFY", "LOG", "签名核验", null, null, "P1", 89L, "boss-1").getId(),
                "那一份里已有同编号的检查项：不再起草");
        assertEquals(proposal.getId(), service.find(LINE, ENV, "SIGN_VERIFY").getId());
        assertEquals(shared.getId(), service.find(LINE, "TEST", "XXL_JOB").getId(), "工单复查按实际生效的那一份清单找同编号的检查项");
        assertEquals(List.of("XXL_JOB"), codes(service.resolveEnabled(LINE, ENV)), "提议停用，不计入");

        // 业务线自己有清单：提议落在它实际生效的那一档
        requiredCheck(LINE, "", "LINE_ONLY", true);
        PatrolRequiredCheckEntity forLine = service.propose(LINE, ENV, "SIGN_VERIFY_2", "LOG", "签名核验 2", null, null, "P1", 90L, "boss-1");
        assertEquals(LINE, forLine.getBusinessLineCode());
        assertEquals("", forLine.getEnvironmentCode(), "落在业务线的全部环境那一档，不是工单所在的生产环境");
        assertEquals(List.of("LINE_ONLY"), codes(service.resolveEnabled(LINE, ENV)));
        assertEquals(5, count("ops_patrol_required_check"));
    }

    private static List<String> codes(List<PatrolRequiredCheckEntity> checks) {
        return checks.stream().map(PatrolRequiredCheckEntity::getCheckCode).toList();
    }
}
