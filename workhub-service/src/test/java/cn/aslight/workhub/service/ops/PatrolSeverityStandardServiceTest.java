package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.PatrolSeverityStandardMapper;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard.Content;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard.Level;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard.Rule;
import cn.aslight.workhub.service.ops.grading.PatrolException;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PatrolSeverityStandardServiceTest extends PatrolClosedLoopTestBase {
    private final ObjectMapper json = new ObjectMapper();
    private final SystemAuditService audit = mock(SystemAuditService.class);
    private PatrolSeverityStandardService service;
    private PatrolSeverityStandardMapper versions;
    private PatrolSeverityStandard original;

    @BeforeEach
    void init() throws Exception {
        for (String sql : PatrolClosedLoopSchema.migrationStatements("V20261228_070000__patrol_severity_standard.sql")) jdbc.execute(sql);
        var cfg = new Configuration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(PatrolSeverityStandardMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(jdbc.getDataSource());
        factory.setConfiguration(cfg);
        versions = new SqlSessionTemplate(factory.getObject()).getMapper(PatrolSeverityStandardMapper.class);
        service = new PatrolSeverityStandardService(versions, new PatrolConfigAudit(audit, json), json);
        original = service.current();
    }

    @Test
    void migrationPreservesAllRulesAndNoOpDoesNotPublishANewVersion() {
        assertEquals(1, original.revision());
        assertEquals(List.of(15, 10, 8, 6), original.content().levels().stream().map(l -> l.rules().size()).toList());
        var job = original.content().levels().getFirst().rules().get(3);
        assertEquals("P0-04", job.id());
        assertTrue(job.basis().contains("该执行未执行") && job.exclusion().contains("EAS"));
        assertTrue(job.note().contains("空批次"));
        assertEquals(original, save(original));
        verifyNoInteractions(audit);
    }

    @Test
    void updatesAreDurableAuditedAndInactiveRulesAreOmittedFromTheAgentGuide() {
        var request = edit(rules -> {
            rules.set(0, new Rule("P0-01", "仅供历史查看", "已停用", "", "", false));
            rules.add(new Rule("P0-16", "  新增情况 ", " 关联事实 ", "示例", "例外", true));
        });
        var saved = save(request);
        assertEquals(2, saved.revision());
        assertEquals(saved, service.current());
        assertEquals("新增情况", saved.content().levels().getFirst().rules().getLast().title());
        assertEquals("reviewer", jdbc.queryForObject(
                "SELECT created_by FROM ops_patrol_severity_standard WHERE revision = 2", String.class));
        verify(audit).operation(eq("reviewer"), eq("ops:system-alert:manage"), eq("UPDATE"),
                eq("PATROL_SEVERITY_STANDARD"), eq("2"), contains("其他灾难性影响"), contains("新增情况"),
                eq("SUCCESS"), isNull(), isNull());
        var live = json.readValue(service.guide(), PatrolSeverityStandard.class);
        assertEquals(2, live.revision());
        assertTrue(service.guide().contains("P0-16"));
        assertTrue(live.content().guidance().contains("文中引用的其他编号不生效"));
        assertFalse(saved.content().guidance().contains("文中引用的其他编号不生效"));
        assertFalse(service.guide().contains("仅供历史查看"));
        assertFalse(service.guide().contains("reviewer"));
        assertFalse(saved.content().levels().getFirst().rules().getFirst().enabled());
        assertEquals(409, assertThrows(PatrolException.class, () -> save(original)).status());
        assertEquals(saved, service.current());
    }

    @Test
    void migrationAppendsToTheLatestCustomizedVersionAndKeepsOldClientsFromResettingIt() throws Exception {
        var edited = save(edit(rules -> {
            rules.set(5, new Rule("P0-06", "泄露核查", "授权范围", "保留备注", "演练数据", false));
            rules.add(new Rule("P0-16", "定制条款", "核实具体影响", "", "", true));
        }));
        String snapshot = versions.latest().contentJson();
        for (String sql : PatrolClosedLoopSchema.migrationStatements("V20270101_222500__patrol_severity_automatic.sql")) {
            jdbc.execute(sql);
        }
        var active = service.current();
        assertEquals(3, active.revision());
        assertEquals(edited.content().levels().getFirst().rules(), active.content().levels().getFirst().rules());
        assertEquals(snapshot, jdbc.queryForObject(
                "SELECT content_json FROM ops_patrol_severity_standard WHERE revision=2", String.class));
        assertTrue(active.content().automatic().computedOnly().contains("P0-06"));
        assertFalse(json.readValue(service.guide(), PatrolSeverityStandard.class).content().automatic()
                .computedOnly().contains("P0-06"));
        assertEquals(active, save(active));
        assertEquals(409, assertThrows(PatrolException.class, () -> save(edited)).status());
        var oldShape = new Content("核实当批证据", active.content().riskGuidance(), active.content().levels());
        var saved = save(new PatrolSeverityStandard(3, oldShape));
        assertEquals(4, saved.revision());
        assertEquals(active.content().automatic(), saved.content().automatic());
        assertEquals(saved, service.current());
        var levels = new ArrayList<>(saved.content().levels());
        var first = levels.getFirst();
        levels.set(0, new Level("P0", first.label(), first.summary(), "旧端试图改时间", first.likelihood(), first.rules()));
        assertThrows(IllegalArgumentException.class,
                () -> save(new PatrolSeverityStandard(4, new Content("原则", "风险", levels))));
        assertEquals(saved, service.current());
    }

    @Test
    void inactiveCrossReferenceDoesNotRestoreTheRuleInTheGuide() {
        var request = edit(rules -> {
            var job = rules.get(3);
            rules.set(3, new Rule(job.id(), job.title(), job.basis(), job.note(), job.exclusion(), false));
        });
        save(request);
        var active = json.readValue(service.guide(), PatrolSeverityStandard.class).content().levels().getFirst().rules();
        assertTrue(active.stream().anyMatch(rule -> rule.basis().contains("P0-04")));
        assertTrue(active.stream().noneMatch(rule -> rule.id().equals("P0-04")));
        assertEquals(14, active.size());
    }

    @Test
    void rejectsBlankInvalidOrReusedNumbersAndEmptyLevels() {
        var bad = List.of(
                edit(rules -> rules.removeLast()),
                edit(rules -> rules.set(0, rules.get(1))),
                edit(rules -> rules.set(0, new Rule("P0-01", " ", "依据", "", "", true))),
                edit(rules -> rules.set(0, new Rule("P0-01", "条件", "依据", "", "", null))),
                edit(rules -> rules.set(0, new Rule("P0-01", "条件", "长".repeat(1201), "", "", true))),
                edit(rules -> rules.replaceAll(r -> new Rule(r.id(), r.title(), r.basis(), "", "", false))),
                new PatrolSeverityStandard(1, new Content("原则", "风险", List.of())));
        for (var request : bad) assertThrows(IllegalArgumentException.class, () -> save(request));
        verifyNoInteractions(audit);
        assertEquals(original, service.current());
    }

    @Test
    void concurrentInsertIsAConflictAndAnAuditFailureRollsBackTheRevision() {
        var request = edit(rules -> rules.add(new Rule("P0-16", "新增条件", "事实", "", "", true)));
        var competing = mock(PatrolSeverityStandardMapper.class);
        when(competing.latest()).thenReturn(versions.latest());
        when(competing.append(anyInt(), anyString(), anyString())).thenThrow(new DuplicateKeyException("revision"));
        var conflict = new PatrolSeverityStandardService(competing, new PatrolConfigAudit(audit, json), json);
        assertEquals(409, assertThrows(PatrolException.class, () -> conflict.save(request, "reviewer")).status());
        verifyNoInteractions(audit);
        doThrow(new IllegalStateException("审计失败")).when(audit)
                .operation(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertThrows(IllegalStateException.class, () -> save(request));
        assertEquals(original, service.current());
    }

    private PatrolSeverityStandard save(PatrolSeverityStandard request) {
        return new TransactionTemplate(manager).execute(status -> service.save(request, "reviewer"));
    }

    private PatrolSeverityStandard edit(Consumer<List<Rule>> change) {
        var content = original.content();
        var levels = new ArrayList<>(content.levels());
        var p0 = levels.getFirst();
        var rules = new ArrayList<>(p0.rules());
        change.accept(rules);
        levels.set(0, new Level("P0", p0.label(), p0.summary(), p0.time(), p0.likelihood(), rules));
        return new PatrolSeverityStandard(original.revision(), new Content(content.guidance(), content.riskGuidance(), levels));
    }
}
