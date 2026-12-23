package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentMemoryData.Head;
import cn.aslight.workhub.model.agent.AgentMemoryEntryResponse.CreateRequest;
import cn.aslight.workhub.model.agent.AgentMemoryRequests.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AgentMemoryInitializationTest extends AgentMemoryFixture {
    private Head upgradedHead() throws Exception {
        mapper.deleteMemoryHead(agent.id());
        AgentConversationSchema.applyMemory(keepAlive);
        var original = store.head(agent.id());
        assertEquals("BLOCKED", original.state());
        return original;
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void otherPlatformsKeepTheExplicitMigrationFlow() throws Exception {
        var original = upgradedHead();
        store.initializeWindowsMemory();
        assertEquals(original, store.head(agent.id()));
        assertFalse(Files.exists(root.resolve(".memory-store")));
    }

    @Test void newHistoryIsIndependentAndLegacyImportCanStillBeRolledBack() throws Exception {
        upgradedHead();
        var legacy = Files.createDirectories(root.resolve(agent.id()).resolve("storage/cli/memories/projects/old/memory"));
        var original = Files.writeString(legacy.resolve("legacy.md"), "归类前不可召回");
        var other = store.head(otherAgent.id());
        store.initializeIdleAgents();
        var first = store.current(agent.id());
        assertTrue(first.items().isEmpty());
        assertEquals(1, first.head().generation());
        assertNotNull(first.head().storeId());
        var version = mapper.memoryVersion(agent.id(), first.head().currentVersionId());
        assertEquals("INITIALIZE_ISOLATED", version.origin());
        assertNull(version.parentId());
        assertTrue(auditPayload(version.origin()).contains("ISOLATED_PENDING_REVIEW"));
        assertTrue(mapper.appliedMemoryPlans(agent.id()).isEmpty());
        assertEquals(other, store.head(otherAgent.id()));
        assertFalse(Files.exists(store.agentDirectory(agent.id()).resolve("backups")));
        service.create(agent.id(), new CreateRequest("new", "", "reference", "新条目"), "owner");
        assertEquals("新条目", service.list(agent.id(), "owner").getFirst().content());
        var preview = migrations.preview(agent.id(), new Preview(List.of("LOCAL"), 2L, "preview"), "owner");
        var choice = new Classification(preview.pendingItems().getFirst(), "PRIVATE", null, null);
        var plan = migrations.classify(agent.id(), preview.planId(),
                new Classify(preview.planHash(), List.of(choice), 2L, "classify"), "owner");
        var result = migrations.apply(agent.id(), plan.planId(), new Apply(plan.planHash(), 2L, "apply"), "owner");
        assertEquals(2, service.list(agent.id(), "owner").size());
        migrations.rollback(agent.id(), plan.planId(), new Rollback("测试回退", result.generation(), "undo"), "owner");
        store.initializeIdleAgents();
        assertEquals(1, auditCount(version.origin()));
        assertEquals(1, service.list(agent.id(), "owner").size());
        assertEquals("新条目", service.list(agent.id(), "owner").getFirst().content());
        assertEquals("归类前不可召回", Files.readString(original));
    }

    @Test void idleAndPlanEligibilityAreRecheckedUnderLock() throws Exception {
        var original = upgradedHead();
        assertEquals(List.of(original), mapper.idleInitialMemoryHeads());
        chatRunRow("in-flight", agent.id(), "QUEUED");
        for (String state : List.of("QUEUED", "RUNNING", "CANCELLING")) {
            jdbc.update("UPDATE pm_agent_run SET status=? WHERE id='in-flight'", state);
            assertTrue(mapper.idleInitialMemoryHeads().isEmpty());
            assertFalse(store.initializeIsolated(original));
        }
        jdbc.update("UPDATE pm_agent_run SET status='FAILED' WHERE id='in-flight'");
        assertEquals(List.of(original), mapper.idleInitialMemoryHeads());
        migrations.preview(agent.id(), new Preview(List.of("CONFIRMED_EMPTY"), 0L, "existing-plan"), "owner");
        assertTrue(mapper.idleInitialMemoryHeads().isEmpty());
        assertFalse(store.initializeIsolated(original));
        assertEquals(original, store.head(agent.id()));
        assertEquals(0, auditCount("INITIALIZE_ISOLATED"));
    }

    @Test void competingWorkersOnlyPublishOneVersion() throws Exception {
        var original = upgradedHead();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> store.initializeIsolated(original));
            var second = executor.submit(() -> store.initializeIsolated(original));
            assertNotEquals(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
        }
        store.initializeIdleAgents();
        assertEquals(1, store.current(agent.id()).head().generation());
        assertEquals(1, auditCount("INITIALIZE_ISOLATED"));
        try (var versions = Files.list(store.agentDirectory(agent.id()).resolve("versions"))) {
            assertEquals(1, versions.count());
        }
    }

    @Test void migratingInconsistentAndPreviouslyPublishedHeadsRemainBlocked() throws Exception {
        var original = upgradedHead();
        for (String assignment : List.of("state='MIGRATING'", "state='BLOCKED',generation=1",
                "generation=0,store_id='orphan'", "store_id=NULL,current_version_id='orphan'")) {
            jdbc.update("UPDATE pm_agent_memory_head SET " + assignment + " WHERE agent_id=?", agent.id());
            assertTrue(mapper.idleInitialMemoryHeads().isEmpty());
            assertFalse(store.initializeIsolated(original));
            assertThrows(AgentMemoryException.class, () -> store.current(agent.id()));
        }
        jdbc.update("UPDATE pm_agent_memory_head SET current_version_id=NULL WHERE agent_id=?", agent.id());
        store.initializeIdleAgents();
        assertEquals(1, store.current(agent.id()).head().generation());
        jdbc.update("UPDATE pm_agent_memory_head SET state='BLOCKED',generation=0,current_version_id=NULL,store_id=NULL "
                + "WHERE agent_id=?", agent.id());
        assertTrue(mapper.idleInitialMemoryHeads().isEmpty());
        assertThrows(AgentMemoryException.class, () -> store.current(agent.id()));
    }

    @Test void failedAuditRollsBackVersionAndHeadTogether() throws Exception {
        var original = upgradedHead();
        jdbc.execute("ALTER TABLE pm_agent_audit ADD CONSTRAINT reject_init CHECK (action <> 'INITIALIZE_ISOLATED')");
        store.initializeIdleAgents();
        assertEquals(original, store.head(agent.id()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_memory_version", Integer.class));
        try (var versions = Files.list(store.agentDirectory(agent.id()).resolve("versions"))) {
            assertEquals(0, versions.count());
        }
        jdbc.execute("ALTER TABLE pm_agent_audit DROP CONSTRAINT reject_init");
        store.initializeIdleAgents();
        assertEquals(1, store.current(agent.id()).head().generation());
        assertEquals(1, auditCount("INITIALIZE_ISOLATED"));
    }

    @Test void unknownStorageIsNotReplaced() throws Exception {
        var original = upgradedHead();
        var identity = Files.writeString(Files.createDirectories(root.resolve(".memory-store")).resolve(".identity"), "invalid");
        store.initializeIdleAgents();
        assertEquals(original, store.head(agent.id()));
        assertEquals("invalid", Files.readString(identity));
        assertEquals(0, auditCount("INITIALIZE_ISOLATED"));
    }
}
