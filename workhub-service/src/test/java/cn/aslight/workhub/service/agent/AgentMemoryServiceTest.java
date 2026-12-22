package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentMemoryEntryResponse;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** 正式版本、索引、旧目录隔离和管理操作。 */
class AgentMemoryServiceTest extends AgentMemoryFixture {
    @Test
    void slugMatchesZcodeRuleOfWorkDirectoryNamePlusLowercasedPathHashPrefix() {
        Path work = root.resolve("agent-1").resolve("work").toAbsolutePath().normalize();
        String identity = System.getProperty("os.name", "").toLowerCase().contains("win")
                ? work.toString().toLowerCase() : work.toString();
        String expected;
        try {
            expected = "work-" + HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        assertEquals(expected, AgentMemoryFiles.slug(work));
        // 不同员工的绝对路径不同 → slug 不同（记忆隔离）
        assertNotEquals(AgentMemoryFiles.slug(work),
                AgentMemoryFiles.slug(root.resolve("agent-2").resolve("work").toAbsolutePath().normalize()));
    }

    @Test
    void listCreateUpdateDeleteKeepEntriesAndIndexInSync() throws Exception {
        assertTrue(service.list(agent.id(), "owner").isEmpty());
        var created = service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest(
                "shift-handover", "交接班注意事项", "reference", "夜班需重点核对账务差异"), "owner");
        assertEquals("shift-handover", created.name());
        assertEquals("reference", created.type());
        assertEquals("夜班需重点核对账务差异", created.content());
        // 文件格式：frontmatter + 正文（与 ZCode 原生一致）
        Path file = memoryDirectory(agent.id()).resolve("shift-handover.md");
        String text = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(text.startsWith("---\nname: shift-handover\n"), text);
        assertTrue(text.contains("description: 交接班注意事项"));
        assertTrue(text.contains("metadata:\n  node_type: memory\n  type: reference"));
        assertTrue(text.trim().endsWith("夜班需重点核对账务差异"));
        // MEMORY.md 索引行同步维护，且索引文件不作为条目
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("second", "第二条", null, "内容二"), "owner");
        var entries = service.list(agent.id(), "owner");
        assertEquals(List.of("second", "shift-handover"), entries.stream().map(AgentMemoryEntryResponse::name).toList());
        String index = Files.readString(memoryDirectory(agent.id()).resolve("MEMORY.md"), StandardCharsets.UTF_8);
        assertTrue(index.startsWith("# Memory Index"));
        assertTrue(index.contains("(shift-handover.md)") && index.contains("交接班注意事项"), index);
        assertTrue(index.contains("(second.md)"));
        // update 按 name 定位文件并保留文件名
        var updated = service.update(agent.id(), "shift-handover", new AgentMemoryEntryResponse.UpdateRequest(
                "新描述", "preference", "新内容"), "owner");
        assertEquals("shift-handover", updated.name());
        assertEquals("preference", updated.type());
        assertTrue(Files.readString(memoryDirectory(agent.id()).resolve("shift-handover.md"), StandardCharsets.UTF_8).contains("新内容"));
        // delete 移除文件与索引行
        service.delete(agent.id(), "second", "owner");
        assertEquals(List.of("shift-handover"), service.list(agent.id(), "owner").stream().map(AgentMemoryEntryResponse::name).toList());
        assertFalse(Files.exists(memoryDirectory(agent.id()).resolve("second.md")));
        // 审计 MEMORY/CREATE、MEMORY/UPDATE、MEMORY/DELETE（不落正文全文）
        assertEquals(2, auditCount("CREATE"));
        assertEquals(1, auditCount("UPDATE"));
        assertEquals(1, auditCount("DELETE"));
        assertFalse(auditPayload("CREATE").contains("夜班"));
    }

    @Test
    void rejectsInvalidNamesOversizedContentAndUnknownEntries() {
        assertThrows(IllegalArgumentException.class, () -> service.create(agent.id(),
                new AgentMemoryEntryResponse.CreateRequest("非法 名称", "d", "t", "c"), "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.create(agent.id(),
                new AgentMemoryEntryResponse.CreateRequest("../escape", "d", "t", "c"), "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.create(agent.id(),
                new AgentMemoryEntryResponse.CreateRequest("a/b", "d", "t", "c"), "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.create(agent.id(),
                new AgentMemoryEntryResponse.CreateRequest("bad-type", "d", "非法类型", "c"), "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.create(agent.id(),
                new AgentMemoryEntryResponse.CreateRequest("too-big", "d", "t", "x".repeat(256 * 1024 + 1)), "owner"));
        // 同名重复创建被拒绝
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("dup", "d", "t", "c1"), "owner");
        assertThrows(IllegalArgumentException.class, () -> service.create(agent.id(),
                new AgentMemoryEntryResponse.CreateRequest("dup", "d", "t", "c2"), "owner"));
        // update 与 delete 对不存在的条目报错
        assertThrows(IllegalArgumentException.class, () -> service.update(agent.id(), "missing",
                new AgentMemoryEntryResponse.UpdateRequest("d", "t", "c"), "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.delete(agent.id(), "missing", "owner"));
    }

    @Test
    void activeChatRunBlocksUiWritesAndTokenlessTools() throws Exception {
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("first", "d", "t", "c"), "owner");
        // 有进行中的对话轮次：UI 写操作拒绝（中文原因）
        chatRunRow("run-active", agent.id(), "RUNNING");
        var blocked = assertThrows(AgentMemoryException.class, () -> service.create(agent.id(),
                new AgentMemoryEntryResponse.CreateRequest("second", "d", "t", "c"), "owner"));
        assertTrue(blocked.getMessage().contains("对话"));
        assertThrows(AgentMemoryException.class, () -> service.update(agent.id(), "first",
                new AgentMemoryEntryResponse.UpdateRequest("d", "t", "c2"), "owner"));
        assertThrows(AgentMemoryException.class, () -> service.delete(agent.id(), "first", "owner"));
        // 读不受限
        assertEquals(1, service.list(agent.id(), "owner").size());
        // 即使只有一个员工活跃，也必须提供有效令牌和匹配的执行实例。
        assertEquals(409, blocked.status());
        assertThrows(IllegalArgumentException.class, () -> service.saveForChatRun("mcp-note", "", null, "由 CLI 写入"));
        assertThrows(IllegalArgumentException.class, () -> service.deleteForChatRun("first"));
        assertEquals(1, service.list(agent.id(), "owner").size());
        // 多个员工同时在对话中：共享 MCP 令牌无法区分归属，明确拒绝
        chatRunRow("run-other", otherAgent.id(), "RUNNING");
        assertThrows(IllegalArgumentException.class, () -> service.saveForChatRun("x", "d", "t", "c"));
        // 无进行中轮次时 MCP 工具同样拒绝
        try (var statement = keepAlive.createStatement()) {
            statement.executeUpdate("UPDATE pm_agent_run SET status='COMPLETED'");
        }
        assertThrows(IllegalArgumentException.class, () -> service.saveForChatRun("x", "d", "t", "c"));
    }

    @Test
    void writeRequiresOwnerOrManageAndEntriesStayIsolated() {
        // 非归属且无 agent:manage：读（员工不可见）与写均拒绝
        assertThrows(AccessDeniedException.class, () -> service.list(agent.id(), "other"));
        assertThrows(AccessDeniedException.class, () -> service.create(agent.id(),
                new AgentMemoryEntryResponse.CreateRequest("x", "d", "t", "c"), "other"));
        // 管理员可读写任意员工的记忆；归属人可写自己的
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("admin-note", "管理员写入", "t", "c"), "owner");
        service.create(otherAgent.id(), new AgentMemoryEntryResponse.CreateRequest("own-note", "d", "t", "私有内容"), "other");
        assertEquals(1, service.list(agent.id(), "owner").size());
        // 员工间记忆隔离：另一员工的记忆互不可见
        assertTrue(service.list(agent.id(), "owner").stream().noneMatch(entry -> entry.content().contains("私有内容")));
        assertTrue(select("small").contains("管理员写入"));
        assertFalse(select("small").contains("私有内容"));
    }

    @Test
    void recallsRelevantContentOverBudget() {
        assertEquals("", select("small"), "无记忆时不注入");
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("small", "小条目", "reference", "内容A"), "owner");
        String section = select("small");
        assertTrue(section.startsWith("## 长期记忆"));
        assertFalse(section.contains("# Memory Index"));
        assertTrue(section.contains("内容A"), "预算内注入条目正文");
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("big", "大条目", "reference", "B".repeat(20_000)), "owner");
        String capped = select("small");
        assertTrue(capped.contains("内容A"));
        assertFalse(capped.contains("仅注入索引"));
        assertFalse(capped.contains("BBBB"));
    }

    @Test
    void unclassifiedLegacyFilesCannotReappearInNewVersion() throws Exception {
        Path cliDirectory = root.resolve("agent-1/storage/cli/memories/projects/work-deadbeefdeadbeef/memory");
        Files.createDirectories(cliDirectory);
        Files.writeString(cliDirectory.resolve("cli-written.md"),
                "---\nname: cli-written\ndescription: CLI 写入\nmetadata:\n  node_type: memory\n  type: fact\n---\n\nCLI 记忆内容", StandardCharsets.UTF_8);
        Files.writeString(cliDirectory.resolve("MEMORY.md"), "# Memory Index\n\n- [CLI 写入](cli-written.md) — CLI 写入\n", StandardCharsets.UTF_8);
        var entries = service.list(agent.id(), "owner");
        assertTrue(entries.isEmpty());
        assertEquals("", select("cli-written"));
        assertTrue(Files.exists(cliDirectory.resolve("cli-written.md")));
    }
}
