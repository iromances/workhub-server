package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentMemoryEntryResponse;
import cn.aslight.workhub.model.agent.AgentScope;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** REQ-5e0a9e11 T-06：平台级记忆——slug 推导与兜底扫描、索引维护、上限与非法输入、进行中轮次拦截（UI 路径）、注入组装。 */
class AgentMemoryServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-28T09:00:00Z"), ZoneOffset.UTC);
    @TempDir
    Path root;
    private Connection keepAlive;
    private AgentMapper mapper;
    private AgentMemoryService service;
    private AgentDefinitionEntity agent;
    private AgentDefinitionEntity otherAgent;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE pm_agent_definition(id VARCHAR(36) PRIMARY KEY,name VARCHAR(200),configuration_json TEXT,enabled BIT,owner_name VARCHAR(100),version BIGINT,created_at DATETIME(6),updated_at DATETIME(6),"
                // REQ-c051a911：定时挂在员工上，预警企微机器人地址也在员工表
                + "schedule_mode VARCHAR(16),cron_expression VARCHAR(120),zone_id VARCHAR(60),misfire_policy VARCHAR(16),schedule_enabled BIT,"
                + "next_run_at DATETIME(6),schedule_instruction TEXT,last_scheduled_at DATETIME(6),schedule_version BIGINT,alert_webhook VARCHAR(700))");
        jdbc.execute("CREATE TABLE pm_agent_run(id VARCHAR(36) PRIMARY KEY,agent_id VARCHAR(36),trigger_key VARCHAR(128),requested_by VARCHAR(100),"
                + "configuration_json TEXT,specification_json TEXT,provider_binding_json TEXT,status VARCHAR(32),step_count INT,elapsed_millis BIGINT,"
                + "cancel_requested BIT,owner_token VARCHAR(64),lease_until DATETIME(6),external_handle TEXT,result_text TEXT,error_message TEXT,"
                + "version BIGINT,created_at DATETIME(6),updated_at DATETIME(6),conversation_id VARCHAR(36),message_id VARCHAR(36),tool_token VARCHAR(64))");
        jdbc.execute("CREATE TABLE pm_agent_audit(id VARCHAR(36) PRIMARY KEY,object_type VARCHAR(50),object_id VARCHAR(64),action VARCHAR(50),actor VARCHAR(100),payload_json TEXT,created_at DATETIME(6))");
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.agent.AgentReportMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.agent.AgentMonitorRunMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);
        var permissions = mock(cn.aslight.workhub.service.auth.PermissionContextService.class);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            var user = new cn.aslight.workhub.model.system.SysUserEntity();
            user.setId("owner".equals(invocation.getArgument(0)) ? 1L : 2L);
            user.setUserName(invocation.getArgument(0));
            return user;
        });
        when(permissions.permissionCodes(anyLong())).thenAnswer(invocation ->
                invocation.getArgument(0).equals(1L)
                        ? List.of("agent:view", "agent:manage", "agent:task:view")
                        : List.of("agent:view", "agent:task:view"));
        var lines = mock(cn.aslight.workhub.dao.project.BusinessLineMapper.class);
        var access = new AgentAccessService(permissions, lines, mapper, json);
        var configs = mock(cn.aslight.workhub.service.system.SysConfigService.class);
        when(configs.findPlainValue(any(), any())).thenReturn(null);
        var workspaces = new AgentWorkspaceService(cn.aslight.workhub.service.ai.TestPromptTemplates.stubEnabledConfigService(),
                new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(json),
                new AgentPlatformGuide(configs), access, json, root.toString());
        service = new AgentMemoryService(mapper, access, workspaces, json, clock);
        agent = agent("agent-1", "owner");
        otherAgent = agent("agent-2", "other");
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    private AgentDefinitionEntity agent(String id, String owner) {
        var entity = new AgentDefinitionEntity(id, "叉车运维员", json.writeValueAsString(
                new AgentConfiguration("叉车运维员", "按职责回答", 1L, "model", List.of(new AgentScope("BL000012", "TEST")), 20, 60, 1)),
                true, owner, 0, LocalDateTime.of(2026, 11, 28, 9, 0), LocalDateTime.of(2026, 11, 28, 9, 0));
        mapper.insertAgent(entity);
        return entity;
    }

    /** 平台写入的记忆目录（slug 推导）。 */
    private Path memoryDirectory(String agentId) throws Exception {
        try (Stream<Path> projects = Files.list(root.resolve(agentId).resolve("storage/cli/memories/projects"))) {
            return projects.findFirst().orElseThrow().resolve("memory");
        }
    }

    private int auditCount(String action) throws Exception {
        try (var statement = keepAlive.createStatement(); var result = statement.executeQuery(
                "SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='MEMORY' AND action='" + action + "'")) {
            result.next();
            return result.getInt(1);
        }
    }

    private String auditPayload(String action) throws Exception {
        try (var statement = keepAlive.createStatement(); var result = statement.executeQuery(
                "SELECT payload_json FROM pm_agent_audit WHERE object_type='MEMORY' AND action='" + action + "'")) {
            result.next();
            return result.getString(1);
        }
    }

    private void chatRunRow(String runId, String agentId, String status) throws Exception {
        try (var statement = keepAlive.createStatement()) {
            statement.executeUpdate("INSERT INTO pm_agent_run(id,agent_id,status,step_count,elapsed_millis,cancel_requested,version) VALUES ('"
                    + runId + "','" + agentId + "','" + status + "',0,0,0,0)");
        }
    }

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
        assertEquals(expected, AgentMemoryService.slug(work));
        // 不同员工的绝对路径不同 → slug 不同（记忆隔离）
        assertNotEquals(AgentMemoryService.slug(work),
                AgentMemoryService.slug(root.resolve("agent-2").resolve("work").toAbsolutePath().normalize()));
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
    void activeChatRunBlocksUiWritesButNotMcpToolWrites() throws Exception {
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("first", "d", "t", "c"), "owner");
        // 有进行中的对话轮次：UI 写操作拒绝（中文原因）
        chatRunRow("run-active", agent.id(), "RUNNING");
        var blocked = assertThrows(IllegalStateException.class, () -> service.create(agent.id(),
                new AgentMemoryEntryResponse.CreateRequest("second", "d", "t", "c"), "owner"));
        assertTrue(blocked.getMessage().contains("对话"));
        assertThrows(IllegalStateException.class, () -> service.update(agent.id(), "first",
                new AgentMemoryEntryResponse.UpdateRequest("d", "t", "c2"), "owner"));
        assertThrows(IllegalStateException.class, () -> service.delete(agent.id(), "first", "owner"));
        // 读不受限
        assertEquals(1, service.list(agent.id(), "owner").size());
        // MCP 工具路径不拦截（工具就在该轮内执行），定位到当前对话中的员工
        var saved = service.saveForChatRun("mcp-note", "MCP 写入", null, "由 CLI 写入");
        assertEquals(agent.id(), saved.get("agentId"));
        assertTrue(service.list(agent.id(), "owner").stream().anyMatch(entry -> entry.name().equals("mcp-note")));
        assertEquals("mcp-note", service.deleteForChatRun("mcp-note").get("name"));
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
        assertTrue(service.injectionSection(agent.id()).contains("管理员写入"));
        assertFalse(service.injectionSection(agent.id()).contains("私有内容"));
    }

    @Test
    void injectionSectionIncludesEntriesUnderBudgetAndIndexOnlyAbove() {
        assertEquals("", service.injectionSection(agent.id()), "无记忆时不注入");
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("small", "小条目", "reference", "内容A"), "owner");
        String section = service.injectionSection(agent.id());
        assertTrue(section.startsWith("## 长期记忆"));
        assertTrue(section.contains("# Memory Index"));
        assertTrue(section.contains("内容A"), "预算内注入条目正文");
        // 超预算：只注入索引并注明可按需读文件
        service.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("big", "大条目", "reference", "B".repeat(20_000)), "owner");
        String capped = service.injectionSection(agent.id());
        assertTrue(capped.contains("仅注入索引"), capped);
        assertFalse(capped.contains("内容A"), "超预算不注入正文");
        assertFalse(capped.contains("BBBB"));
    }

    @Test
    void fallbackScanReadsCliWrittenDirectoryWhenSlugMismatches() throws Exception {
        // CLI 在另一 slug 目录写入记忆（模拟哈希推导与实际不一致）：列表与注入走兜底扫描
        Path cliDirectory = root.resolve("agent-1/storage/cli/memories/projects/work-deadbeefdeadbeef/memory");
        Files.createDirectories(cliDirectory);
        Files.writeString(cliDirectory.resolve("cli-written.md"),
                "---\nname: cli-written\ndescription: CLI 写入\nmetadata:\n  node_type: memory\n  type: fact\n---\n\nCLI 记忆内容", StandardCharsets.UTF_8);
        Files.writeString(cliDirectory.resolve("MEMORY.md"), "# Memory Index\n\n- [CLI 写入](cli-written.md) — CLI 写入\n", StandardCharsets.UTF_8);
        var entries = service.list(agent.id(), "owner");
        assertEquals(1, entries.size());
        assertEquals("cli-written", entries.getFirst().name());
        assertEquals("fact", entries.getFirst().type());
        assertTrue(service.injectionSection(agent.id()).contains("CLI 记忆内容"));
    }
}
