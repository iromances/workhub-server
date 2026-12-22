package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentMemoryData.*;
import cn.aslight.workhub.model.agent.AgentMemoryRequests.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class AgentMemoryGrantsTest extends AgentMemoryFixture {
    private final AgentScope scope = new AgentScope("BL000012", "TEST");

    private Context ctx(String agentId, long actor, AgentScope scope) {
        return new Context("run", "conversation", agentId, actor, "USER", null,
                scope == null ? Mode.PRIVATE : Mode.SCOPED, scope == null ? null : scope.businessLineCode(),
                scope == null ? null : scope.environmentCode(), null, null, 0, 0, "ACTIVE", "attempt", "hash");
    }

    private Share enterprise() {
        service.create(otherAgent.id(), new AgentMemoryEntryResponse.CreateRequest("case", "审核案例", "reference", "脱敏内容"),
                "other", scope, 0L, "create");
        var entry = service.state(otherAgent.id(), "other", scope).entries().getFirst();
        return new Share("KNOWLEDGE", entry.entryId(), entry.entryRevision(), agent.id(), scope,
                clock.instant().plusSeconds(60), "巡检使用", 1L, "proposal");
    }

    @Test void knowledgeRequiresIndependentReviewOfThisRevisionAndExpiresAtExactInstant() {
        var input = enterprise();
        var pending = grants.create(otherAgent.id(), input, "other");
        assertEquals("PENDING", pending.status());
        assertEquals(pending, grants.create(otherAgent.id(), input, "other"));
        assertTrue(grants.active(ctx(agent.id(), 1, scope)).isEmpty());
        assertEquals(1, grants.list(otherAgent.id(), "PENDING", 1, 100, "owner").total());
        assertEquals("脱敏内容", grants.detail(otherAgent.id(), pending.grantId(), "owner").reviewMaterial().content());
        var approval = new Decision("APPROVE", "已核对", 0L, "review");
        assertThrows(AgentMemoryException.class, () -> grants.decide(otherAgent.id(), pending.grantId(), approval, false, "other"));
        var active = grants.decide(otherAgent.id(), pending.grantId(), approval, false, "owner");
        assertEquals("ACTIVE", active.status());
        assertEquals(active, grants.decide(otherAgent.id(), pending.grantId(), approval, false, "owner"));
        assertEquals(1, grants.active(ctx(agent.id(), 1, scope)).size());
        assertTrue(grants.active(ctx(agent.id(), 1, null)).isEmpty());
        assertTrue(grants.active(ctx(agent.id(), 1, new AgentScope("BL000012", "PROD"))).isEmpty());
        assertTrue(service.list(agent.id(), "owner", scope).isEmpty());
        var later = new AgentMemoryStore(mapper, store.access, workspaces, json,
                Clock.offset(clock, Duration.ofSeconds(60)), new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource)));
        var expired = new AgentMemoryGrants(later);
        assertEquals("EXPIRED", expired.detail(otherAgent.id(), pending.grantId(), "owner").status());
        assertTrue(expired.active(ctx(agent.id(), 1, scope)).isEmpty());
        assertThrows(AgentMemoryException.class, () -> grants.decide(otherAgent.id(), pending.grantId(),
                new Decision(null, "撤回", 0L, "wrong-version"), true, "other"));
        assertEquals("REVOKED", grants.decide(otherAgent.id(), pending.grantId(),
                new Decision(null, "撤回", 1L, "revoke"), true, "other").status());
        assertTrue(grants.active(ctx(agent.id(), 1, scope)).isEmpty());
    }

    @Test void personalPreferencesRequireSameOwnerAndCannotBeReadByProxyOrScopedTask() {
        var target = agent("second", "owner");
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("order", "", "preference", "按优先级"), "owner");
        var entry = service.state(agent.id(), "owner", null).entries().getFirst();
        var forbidden = new Share("PERSONAL", entry.entryId(), entry.entryRevision(), otherAgent.id(), null, null,
                "个人偏好", 1L, "bad");
        assertThrows(AgentMemoryException.class, () -> grants.create(agent.id(), forbidden, "owner"));
        var grant = grants.create(agent.id(), new Share("PERSONAL", entry.entryId(), entry.entryRevision(),
                target.id(), null, null, "个人偏好", 1L, "ok"), "owner");
        assertEquals(1, grants.active(ctx(target.id(), 1, null)).size());
        assertTrue(grants.active(ctx(target.id(), 2, null)).isEmpty());
        assertTrue(grants.active(ctx(target.id(), 1, scope)).isEmpty());
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("unrelated", "", null, "其他内容"), "owner");
        assertEquals(1, grants.active(ctx(target.id(), 1, null)).size());
        service.delete(agent.id(), "order", "owner");
        assertEquals("REVOKED", grants.detail(agent.id(), grant.grantId(), "owner").status());
        assertTrue(grants.active(ctx(target.id(), 1, null)).isEmpty());
        var restore = new Restore(entry.entryRevision(), "恢复用户偏好", 3L, "restore");
        var restored = service.restore(agent.id(), entry.entryId(), restore, "owner");
        assertEquals(restored, service.restore(agent.id(), entry.entryId(), restore, "owner"));
        assertNotEquals(entry.entryRevision(), restored.entryRevision());
        assertEquals(4, restored.generation());
        assertTrue(grants.active(ctx(target.id(), 1, null)).isEmpty());
        var history = service.history(agent.id(), entry.entryId(), 1, 20, "owner").items();
        assertEquals(List.of("RESTORE", "CREATE"), history.stream().map(AgentMemoryService.Revision::origin).toList());
        assertEquals(List.of("CURRENT", "HISTORICAL"), history.stream().map(AgentMemoryService.Revision::status).toList());
    }

    @Test void editingKnowledgeRevokesReferencesAndReapprovalOfRetiredGrantIsRejected() {
        var input = enterprise();
        var grant = grants.create(otherAgent.id(), input, "other");
        grants.decide(otherAgent.id(), grant.grantId(), new Decision("APPROVE", "通过", 0L, "approve"), false, "owner");
        service.update(otherAgent.id(), "case", new AgentMemoryEntryResponse.UpdateRequest(null, "reference", "新内容"),
                "other", scope, 1L, "change");
        assertEquals("REVOKED", grants.detail(otherAgent.id(), grant.grantId(), "owner").status());
        assertThrows(AgentMemoryException.class, () -> grants.decide(otherAgent.id(), grant.grantId(),
                new Decision("APPROVE", "重用", 2L, "retry"), false, "owner"));
        service.restore(otherAgent.id(), input.entryId(), new Restore(input.entryRevision(), "恢复", 2L, "restore"), "other");
        assertTrue(grants.active(ctx(agent.id(), 1, scope)).isEmpty());
        assertEquals("脱敏内容", service.list(otherAgent.id(), "other", scope).getFirst().content());
    }

    @Test void approvalRejectionAndOwnerRevocationAreDistinctFinalStates() {
        var request = enterprise();
        var grant = grants.create(otherAgent.id(), request, "other");
        var denied = grants.decide(otherAgent.id(), grant.grantId(), new Decision("REJECT", "材料不完整", 0L, "reject"),
                false, "owner");
        assertEquals("REJECTED", denied.status());
        assertNull(grants.detail(otherAgent.id(), grant.grantId(), "owner").reviewMaterial());
        assertTrue(grants.active(ctx(agent.id(), 1, scope)).isEmpty());
        assertThrows(AgentMemoryException.class, () -> grants.decide(otherAgent.id(), grant.grantId(),
                new Decision("APPROVE", "通过", 1L, "again"), false, "owner"));
    }

    @Test void rejectsSecretsAndDoesNotExposeBodiesInAuditOrOperationReceipts() {
        for (String secret : List.of("api_key=synthetic-secret", "Bearer synthetic-token", "13900000001", "sample@example.com")) {
            assertEquals("SENSITIVE_CONTENT", assertThrows(AgentMemoryException.class,
                    () -> service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("n", "", null, secret), "owner")).code());
        }
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("n", "说明", null, "合成正文"), "owner", scope, 0L, "key");
        String audit = jdbc.queryForObject("SELECT payload_json FROM pm_agent_audit", String.class);
        String reply = jdbc.queryForObject("SELECT result_ref FROM pm_agent_memory_operation WHERE operation <> 'PROBE'", String.class);
        assertFalse(audit.contains("合成正文") || reply.contains("合成正文"));
        var event = json.readTree(audit);
        var receipt = json.readTree(reply);
        assertEquals(AgentMemoryFiles.hash("key"), event.path("requestKeyHash").asText());
        assertEquals(AgentMemoryFiles.scopeKey(scope), event.path("scope").asText());
        assertEquals(receipt.path("operationId"), event.path("operationId"));
        assertEquals(receipt.path("versionId"), event.path("versionId"));
        assertEquals(receipt.path("entryRevision"), event.path("entryRevision"));
        assertEquals("REQUEST_CONFLICT", assertThrows(AgentMemoryException.class,
                () -> service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("n", "", null, "新值"),
                        "owner", scope, 0L, "key")).code());
    }
}
