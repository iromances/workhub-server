package cn.aslight.workhub.service.ops.patrol;

import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.PatrolCheckRequest;
import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.service.ops.signal.PatrolSignalTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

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
        assertThrows(IllegalArgumentException.class, () -> service.create(request(LINE, ENV, "TOO_LOW", "P3", null), "admin"));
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
    void updateChangesTheContentButNotTheIdentity() {
        PatrolRequiredCheckEntity created = service.create(request(LINE, ENV, "XXL_JOB", "P1", null), "admin");

        PatrolRequiredCheckEntity updated = service.update(created.getId(), request(OTHER_LINE, "TEST", "RENAMED", "P0", false), "ops");

        assertEquals(LINE, updated.getBusinessLineCode(), "业务线、环境与编号创建后不能改");
        assertEquals(ENV, updated.getEnvironmentCode());
        assertEquals("XXL_JOB", updated.getCheckCode());
        assertEquals("P0", updated.getDefaultSeverity());
        assertFalse(updated.getEnabled());
        assertEquals("ops", updated.getUpdatedBy());
        verify(audit).operation(eq("ops"), eq("ops:system-alert:manage"), eq("UPDATE"), eq("PATROL_REQUIRED_CHECK"),
                eq(String.valueOf(created.getId())), anyString(), anyString(), eq("SUCCESS"), isNull(), isNull());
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
}
