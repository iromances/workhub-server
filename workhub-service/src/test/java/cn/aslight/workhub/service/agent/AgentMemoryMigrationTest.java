package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentMemoryRequests.*;
import cn.aslight.workhub.service.agent.AgentMemoryMigrations.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import static org.junit.jupiter.api.Assertions.*;

class AgentMemoryMigrationTest extends AgentMemoryFixture {
    private Path directory(String slug) throws Exception {
        return Files.createDirectories(root.resolve(agent.id()).resolve("storage/cli/memories/projects").resolve(slug).resolve("memory"));
    }

    private View preview(String key) {
        return migrations.preview(agent.id(), new Preview(List.of("LOCAL"), store.head(agent.id()).generation(), key), "owner");
    }

    private View classify(View view, String key) {
        var choices = migrations.pending(agent.id(), view.planId(), "owner").items().stream()
                .map(i -> new Classification(i.itemId(), "PRIVATE", null, null)).toList();
        var input = new Classify(view.planHash(), choices, store.head(agent.id()).generation(), key);
        return migrations.classify(agent.id(), view.planId(), input, "owner");
    }

    private Result apply(View view, String key) {
        return migrations.apply(agent.id(), view.planId(), new Apply(view.planHash(),
                store.head(agent.id()).generation(), key), "owner");
    }

    @Test void legacyRootsAreExplicitAndExistingEmployeesStayBlockedUntilInventory() throws Exception {
        var existing = mapper.memoryHead(otherAgent.id());
        assertEquals("READY", existing.state());
        mapper.deleteMemoryHead(agent.id());
        AgentConversationSchema.applyMemory(keepAlive);
        assertEquals(existing, mapper.memoryHead(otherAgent.id()));
        assertEquals("BLOCKED", service.state(agent.id(), "owner", null).state());
        assertThrows(AgentMemoryException.class, () -> service.list(agent.id(), "owner"));
        assertThrows(AgentMemoryException.class, () -> preview("missing"));
        assertThrows(AgentMemoryException.class, () -> migrations.preview(agent.id(),
                new Preview(List.of("../agent-2"), 0L, "invalid"), "owner"));
        var empty = migrations.preview(agent.id(), new Preview(List.of("CONFIRMED_EMPTY"), 0L, "empty"), "owner");
        assertEquals("READY", empty.state());
        assertEquals("APPLIED", apply(empty, "apply-empty").state());
        var published = store.current(agent.id()).head();
        assertEquals(1, published.generation());
        AgentConversationSchema.applyMemory(keepAlive);
        assertEquals(published, store.current(agent.id()).head());
        assertEquals(existing, mapper.memoryHead(otherAgent.id()));
    }

    @Test void migrationKeepsBothSlugsTogetherAfterChangesAndRestartWithoutResurrectingDeletions() throws Exception {
        Path old = directory("work-old");
        Path fresh = directory("work-new");
        Files.writeString(old.resolve("a.md"), "原值A");
        Files.writeString(old.resolve("b.md"), "原值B");
        Files.writeString(fresh.resolve("b.md"), "原值B");
        var view = preview("preview");
        assertEquals("PREVIEWED", view.state());
        assertEquals(2, view.counts().get("rebuildIndexes"));
        assertEquals(view, preview("preview"));
        assertTrue(service.list(agent.id(), "owner").isEmpty());
        assertThrows(AgentMemoryException.class, () -> apply(view, "not-classified"));
        var ready = classify(view, "classify");
        assertEquals("READY", ready.state());
        assertEquals(1, ready.counts().get("duplicates"));
        assertNotEquals(view.planHash(), ready.planHash());
        assertThrows(AgentMemoryException.class, () -> apply(view, "stale"));
        var request = new Apply(ready.planHash(), 0L, "apply");
        var result = migrations.apply(agent.id(), view.planId(), request, "owner");
        assertEquals(result, migrations.apply(agent.id(), view.planId(), request, "owner"));
        assertEquals(1, result.generation());
        assertEquals(2, service.list(agent.id(), "owner").size());
        assertTrue(Files.exists(store.agentDirectory(agent.id()).resolve("backups").resolve(view.planId())
                .resolve(result.operationId()).resolve(view.pendingItems().getFirst() + ".md")));
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("c", "新", null, "新值C"), "owner");
        service.update(agent.id(), "a", new AgentMemoryEntryResponse.UpdateRequest("修改", "reference", "新值A"), "owner");
        service.delete(agent.id(), "b", "owner");
        var restarted = new AgentMemoryStore(mapper, store.access, workspaces, json,
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        var snapshot = restarted.current(agent.id());
        assertEquals(4, snapshot.head().generation());
        assertEquals("新值A", restarted.body(snapshot.find(null, "a")).content());
        assertEquals("新值C", restarted.body(snapshot.find(null, "c")).content());
        assertNull(snapshot.find(null, "b"));
        assertTrue(select("a").contains("新值A"));
        String index = Files.readString(memoryDirectory(agent.id()).resolve("MEMORY.md"));
        assertTrue(index.contains("(a.md)") && index.contains("(c.md)"));
        assertFalse(index.contains("(b.md)"));
        assertEquals("原值A", Files.readString(old.resolve("a.md")));
        assertEquals("APPLIED", preview("preview-again").state());
        assertEquals(result, apply(ready, "apply-again"));
        assertEquals(4, store.head(agent.id()).generation());
        assertEquals(1, auditCount("MIGRATE"));
    }

    @Test void identicalMaterialFromAnotherProjectStillNeedsScopeConfirmation() throws Exception {
        Files.writeString(directory("legacy-a").resolve("probe.md"), "一致内容");
        var first = classify(preview("initial"), "classify-a");
        apply(first, "commit-a");
        Files.writeString(directory("legacy-b").resolve("probe.md"), "一致内容");
        var changed = preview("pre-b");
        assertEquals("PREVIEWED", changed.state());
        assertEquals(1, changed.pendingItems().size());
        var scope = new AgentScope("BL000012", "TEST");
        var choice = new Classification(changed.pendingItems().getFirst(), "SCOPED", scope, null);
        var ready = migrations.classify(agent.id(), changed.planId(),
                new Classify(changed.planHash(), List.of(choice), 1L, "decide-b"), "owner");
        apply(ready, "commit-b");
        assertEquals("一致内容", service.list(agent.id(), "owner", scope).getFirst().content());
        assertEquals("一致内容", service.list(agent.id(), "owner").getFirst().content());
    }

    @Test void conflictNeedsExplicitOwnerDecisionAndMissingBodyCannotBeClassifiedAway() throws Exception {
        Path one = directory("old");
        Path two = directory("new");
        Files.writeString(one.resolve("same.md"), "1");
        Files.writeString(two.resolve("same.md"), "2");
        Files.writeString(two.resolve("ignored.md"), "隔离资料");
        var conflict = preview("pre");
        assertEquals("CONFLICT", conflict.state());
        assertThrows(AccessDeniedException.class, () -> migrations.pending(agent.id(), conflict.planId(), "other"));
        var items = migrations.pending(agent.id(), conflict.planId(), "owner").items();
        var choices = new ArrayList<Classification>();
        for (var item : items) {
            if (item.name().equals("ignored")) choices.add(new Classification(item.itemId(), "KEEP_ISOLATED", null, null));
            else if (choices.stream().noneMatch(c -> "PRIVATE".equals(c.action()))) {
                choices.add(new Classification(item.itemId(), "PRIVATE", null, null));
            } else choices.add(new Classification(item.itemId(), "RENAME", new AgentScope("BL000012", "TEST"), "second"));
        }
        var ready = migrations.classify(agent.id(), conflict.planId(), new Classify(conflict.planHash(), choices, 0L, "decide"), "owner");
        assertEquals("READY", ready.state());
        assertEquals(1, ready.counts().get("isolated"));
        apply(ready, "switch");
        assertEquals(1, service.list(agent.id(), "owner").size());
        assertFalse(select("ignored").contains("隔离资料"));
        assertEquals("second", service.list(agent.id(), "owner", new AgentScope("BL000012", "TEST")).getFirst().name());
        Files.writeString(two.resolve("MEMORY.md"), "# Memory Index\n- [丢失](gone.md)\n");
        var broken = preview("broken");
        assertTrue(broken.conflicts().stream().anyMatch(c -> c.startsWith("MISSING_BODY/")));
        assertThrows(AgentMemoryException.class, () -> apply(broken, "deny"));
        assertEquals(1, store.head(agent.id()).generation());
    }

    @Test void changeBetweenScanAndCommitOrAnActiveRunPreventsPublication() throws Exception {
        Path file = Files.writeString(directory("old").resolve("note.md"), "原值");
        var ready = classify(preview("pre"), "decide");
        chatRunRow("active", agent.id(), "QUEUED");
        assertEquals("ACTIVE_RUN", assertThrows(AgentMemoryException.class, () -> apply(ready, "busy")).code());
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED'");
        Files.writeString(file, "被修改");
        assertEquals("MIGRATION_CONFLICT", assertThrows(AgentMemoryException.class, () -> apply(ready, "apply")).code());
        assertEquals(0, store.current(agent.id()).head().generation());
        assertEquals("CONFLICT", migrations.detail(agent.id(), ready.planId(), "owner").state());
        assertEquals(1, auditCount("MIGRATION_REJECTED"));
        assertThrows(AgentMemoryException.class, () -> migrations.preview(agent.id(),
                new Preview(List.of("CONFIRMED_EMPTY"), 0L, "skip"), "owner"));
    }

    @Test void rollbackDropsOnlyUnmodifiedImportsAndRetainsSubsequentWritesAndDeletes() throws Exception {
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("before", "", null, "旧库"), "owner");
        Path dir = directory("legacy");
        for (String n : List.of("keep", "drop", "edited")) Files.writeString(dir.resolve(n + ".md"), n);
        var ready = classify(preview("pre"), "decide");
        apply(ready, "apply");
        service.update(agent.id(), "edited", new AgentMemoryEntryResponse.UpdateRequest(null, null, "已更新"), "owner");
        service.delete(agent.id(), "before", "owner");
        service.delete(agent.id(), "drop", "owner");
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("new", "", null, "新写入"), "owner");
        var request = new Rollback("核对差异", 6L, "rollback");
        var result = migrations.rollback(agent.id(), ready.planId(), request, "owner");
        assertEquals("ROLLED_BACK", result.state());
        assertEquals(7, result.generation());
        assertEquals(result, migrations.rollback(agent.id(), ready.planId(), request, "owner"));
        var list = service.list(agent.id(), "owner");
        assertEquals(List.of("edited", "new"), list.stream().map(AgentMemoryEntryResponse::name).toList());
        assertEquals("已更新", list.getFirst().content());
        assertTrue(preview("after-rollback").pendingItems().isEmpty());
    }

    @Test void missingOrOverlappingRegisteredRootsCannotMasqueradeAsEmpty() {
        var key = "workhub.agent.memory-import-roots.old";
        var invalid = new org.springframework.mock.env.MockEnvironment()
                .withProperty(key, root.resolve(".memory-store").toString());
        assertThrows(AgentMemoryException.class, () -> new AgentMemoryMigrations(store, invalid));
        var absent = root.resolveSibling("offline-" + UUID.randomUUID());
        var registered = new AgentMemoryMigrations(store,
                new org.springframework.mock.env.MockEnvironment().withProperty(key, absent.toString()));
        assertThrows(AgentMemoryException.class, () -> registered.preview(agent.id(),
                new Preview(List.of("CONFIRMED_EMPTY"), 0L, "empty-but-offline"), "owner"));
        assertFalse(Files.exists(absent));
    }

    @Test void crashWhileBuildingOrDuringPointerUpdateKeepsTheLastCompleteVersion() throws Exception {
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("baseline", "", null, "一致版本"), "owner");
        Path original = Files.writeString(directory("legacy").resolve("source.md"), "备份原件");
        for (String fault : List.of("build", "verify", "pointer", "receipt")) {
            var ready = classify(preview("preview-" + fault), "classification-" + fault);
            String key = "try-" + fault;
            var command = new Apply(ready.planHash(), 1L, key);
            try (var failing = faultyStore(fault)) {
                var broken = new AgentMemoryMigrations(failing);
                assertThrows(IllegalStateException.class, () -> broken.apply(agent.id(), ready.planId(), command, "owner"));
            }
            assertEquals("备份原件", Files.readString(original));
            var current = store.current(agent.id());
            assertEquals("一致版本", store.body(current.find(null, "baseline")).content());
            var result = migrations.detail(agent.id(), ready.planId(), "owner");
            if ("receipt".equals(fault)) {
                assertEquals("APPLIED", result.state());
                assertEquals(2, current.head().generation());
                assertEquals("备份原件", store.body(current.find(null, "source")).content());
                assertEquals(result.receipt(), migrations.apply(agent.id(), ready.planId(), command, "owner"));
            } else {
                assertEquals("BLOCKED", result.state());
                assertEquals(1, current.head().generation());
                assertNull(current.find(null, "source"));
                assertEquals(0, auditCount("MIGRATE"));
            }
        }
        assertEquals(1, auditCount("MIGRATE"));
        assertEquals(3, auditCount("MIGRATION_REJECTED"));
    }

    private AgentMemoryStore faultyStore(String fault) {
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        return new AgentMemoryStore(mapper, store.access, workspaces, json, clock, tx) {
            private boolean switched;
            private int reads;

            @Override AgentMemoryFiles.Body body(Item item) {
                if ("build".equals(fault) && ++reads == 2) throw new IllegalStateException("构建中断");
                if ("verify".equals(fault) && item.file() != null && item.file().toString().contains(".pending-")) {
                    throw new IllegalStateException("候选校验中断");
                }
                return super.body(item);
            }

            @Override long publish(Candidate candidate) {
                long generation = super.publish(candidate);
                if ("pointer".equals(fault)) throw new IllegalStateException("事务提交前中断");
                switched = true;
                return generation;
            }

            @Override <T> T transaction(java.util.function.Supplier<T> action) {
                T result = super.transaction(action);
                if ("receipt".equals(fault) && switched) {
                    switched = false;
                    throw new IllegalStateException("提交后回执丢失");
                }
                return result;
            }
        };
    }

    @Test void crashedExecutorCanOnlyBeReclaimedAfterItsFenceExpires() throws Exception {
        Files.writeString(directory("legacy").resolve("probe.md"), "重试保留值");
        var view = classify(preview("pre"), "decision");
        var active = new View(view.planId(), view.planHash(), view.counts(), view.conflicts(), view.pendingItems(),
                "APPLYING", "lost-lease", null);
        jdbc.update("UPDATE pm_agent_memory_operation SET state='APPLYING',result_ref=? WHERE operation_id=?",
                json.writeValueAsString(active), view.planId());
        jdbc.update("UPDATE pm_agent_memory_head SET state='MIGRATING',updated_at=? WHERE agent_id=?", store.now(), agent.id());
        assertThrows(AgentMemoryException.class, () -> apply(view, "too-early"));
        assertThrows(AgentMemoryException.class, () -> store.current(agent.id()));
        jdbc.update("UPDATE pm_agent_memory_head SET updated_at=? WHERE agent_id=?", store.now().minusMinutes(11), agent.id());
        assertEquals("APPLIED", apply(view, "reclaim").state());
        assertEquals("重试保留值", service.list(agent.id(), "owner").getFirst().content());
        assertEquals(1, auditCount("MIGRATE"));
    }

    @Test void rollbackCannotSkipAnotherMigration() throws Exception {
        var legacy = directory("old");
        Files.writeString(legacy.resolve("first.md"), "第一次导入");
        var first = classify(preview("pre1"), "decision1");
        apply(first, "first");
        Files.writeString(legacy.resolve("second.md"), "第二次导入");
        apply(classify(preview("pre2"), "decision2"), "second");
        var head = store.head(agent.id());
        assertEquals("ROLLBACK_CONFLICT", assertThrows(AgentMemoryException.class,
                () -> migrations.rollback(agent.id(), first.planId(), new Rollback("尝试跨计划回退", 2L, "undo"), "owner")).code());
        assertEquals("BLOCKED", store.head(agent.id()).state());
        assertEquals(head.currentVersionId(), store.head(agent.id()).currentVersionId());
        assertThrows(AgentMemoryException.class, () -> service.list(agent.id(), "owner"));
    }

    @Test void symlinkHardLinkAndDamagedActiveFileAreRejected() throws Exception {
        Path folder = directory("legacy");
        Path outside = Files.writeString(root.resolve("outside.md"), "其他范围");
        Path alias = Files.createSymbolicLink(folder.resolve("outside.md"), outside);
        assertThrows(AgentMemoryException.class, () -> preview("symlink"));
        Files.delete(alias);
        Files.createLink(alias, outside);
        assertThrows(AgentMemoryException.class, () -> preview("hard-link"));
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("demo", "", null, "有效内容"), "owner");
        Files.writeString(memoryDirectory(agent.id()).resolve("demo.md"), "无效内容");
        assertEquals(503, assertThrows(AgentMemoryException.class, () -> service.list(agent.id(), "owner")).status());
    }
}
