package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.service.system.DictService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.mockito.Mockito;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;

/** REQ-5e0a9e11 T-15：submit_deliverable——工位目录边界、类型白名单、大小与单轮上限、SHA-256 与审计。 */
class AgentDeliverableServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-28T09:00:00Z"), ZoneOffset.UTC);
    @TempDir
    Path workspaceRoot;
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private AgentDeliverableService service;
    private final String agentId = "agent-1";
    private String chatRunId;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        createPermissionTables();
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261104_014200__add_agent_workbench.sql"));
        AgentConversationSchema.apply(keepAlive);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        var mapper = sessions.getMapper(AgentMapper.class);
        var access = new AgentAccessService(Mockito.mock(cn.aslight.workhub.service.auth.PermissionContextService.class),
                Mockito.mock(cn.aslight.workhub.dao.project.BusinessLineMapper.class), mapper, json);
        var configs = Mockito.mock(cn.aslight.workhub.service.system.SysConfigService.class);
        Mockito.when(configs.findPlainValue(any(), any())).thenReturn(null);
        var workspaces = new AgentWorkspaceService(cn.aslight.workhub.service.ai.TestPromptTemplates.stubEnabledConfigService(),
                new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(json),
                new AgentPlatformGuide(configs), access, Mockito.mock(DictService.class), json, workspaceRoot.toString());
        service = new AgentDeliverableService(mapper, workspaces, json, clock);
        insertAgent();
        String dutyTaskId = insertDutyTask();
        chatRunId = insertChatRun(dutyTaskId);
        Files.createDirectories(workspace(agentId).resolve("work"));
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    private Path workspace(String agentId) {
        return workspaceRoot.resolve(agentId);
    }

    @Test
    void submitsWorkspaceFileWithSha256AndAudit() throws Exception {
        Path file = workspace(agentId).resolve("work").resolve("report.html");
        Files.writeString(file, "<html><body>巡检报告</body></html>");
        var result = service.submitForChatRun("work/report.html", null, "本轮巡检报告");
        assertEquals("report.html", result.get("filename"));
        assertEquals("text/html", result.get("contentType"));
        assertEquals(Files.size(file), ((Number) result.get("sizeBytes")).longValue());
        assertEquals(sha256(Files.readAllBytes(file)), result.get("sha256"));
        var row = jdbc.queryForMap("SELECT agent_id,run_id,message_id,filename,content_type,size_bytes,sha256,description,content,created_by FROM pm_agent_deliverable WHERE id=?",
                result.get("id"));
        assertEquals(agentId, row.get("AGENT_ID"));
        assertEquals(chatRunId, row.get("RUN_ID"));
        assertNull(row.get("MESSAGE_ID"), "入库时 message_id 为空，finishChat 收尾回填");
        assertEquals("owner", row.get("CREATED_BY"), "created_by 为运行发起人");
        assertEquals("本轮巡检报告", row.get("DESCRIPTION"));
        assertArrayEquals(Files.readAllBytes(file), (byte[]) row.get("CONTENT"));
        // 审计 DELIVERABLE/CREATE：不落内容
        var audit = jdbc.queryForMap("SELECT object_type,action,payload_json FROM pm_agent_audit WHERE object_type='DELIVERABLE'");
        assertEquals("CREATE", audit.get("ACTION"));
        String payload = (String) audit.get("PAYLOAD_JSON");
        assertTrue(payload.contains("\"filename\":\"report.html\"") && payload.contains("\"sha256\""), payload);
        assertFalse(payload.contains("巡检报告</body>"), payload);
    }

    @Test
    void rejectsPathsOutsideWorkspaceDirectoriesSymlinksAndMissingFiles() throws Exception {
        Files.writeString(workspace(agentId).resolve("work").resolve("ok.md"), "# ok");
        // 越界：相对路径逃出工位目录与绝对路径均拒绝
        Files.writeString(workspaceRoot.resolve("outside.txt"), "outside");
        var escape = assertThrows(IllegalArgumentException.class,
                () -> service.submitForChatRun("../outside.txt", null, null));
        assertTrue(escape.getMessage().contains("工位目录"), escape.getMessage());
        var absolute = assertThrows(IllegalArgumentException.class,
                () -> service.submitForChatRun(workspaceRoot.resolve("outside.txt").toAbsolutePath().toString(), null, null));
        assertTrue(absolute.getMessage().contains("工位目录"), absolute.getMessage());
        // 目录与不存在路径拒绝（须为普通文件）
        var directory = assertThrows(IllegalArgumentException.class, () -> service.submitForChatRun("work", null, null));
        assertTrue(directory.getMessage().contains("普通文件"), directory.getMessage());
        assertThrows(IllegalArgumentException.class, () -> service.submitForChatRun("work/missing.md", null, null));
        // 符号链接拒绝（需要文件系统支持；不支持时跳过）
        Path link = workspace(agentId).resolve("work").resolve("link.md");
        try {
            Files.createSymbolicLink(link, workspace(agentId).resolve("work").resolve("ok.md"));
        } catch (UnsupportedOperationException | java.io.IOException ignored) {
            link = null;
        }
        if (link != null) {
            var symlink = assertThrows(IllegalArgumentException.class, () -> service.submitForChatRun("work/link.md", null, null));
            assertTrue(symlink.getMessage().contains("普通文件"), symlink.getMessage());
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_deliverable", Integer.class));
    }

    @Test
    void rejectsDisallowedExtensionsAndBadFilenames() throws Exception {
        Path exe = workspace(agentId).resolve("work").resolve("tool.exe");
        Files.writeString(exe, "MZ");
        var extension = assertThrows(IllegalArgumentException.class, () -> service.submitForChatRun("work/tool.exe", null, null));
        assertTrue(extension.getMessage().contains("不支持的交付物类型"), extension.getMessage());
        // 白名单外扩展名的覆盖文件名同样拒绝；文件名不能携带路径分隔符
        Path html = workspace(agentId).resolve("work").resolve("a.html");
        Files.writeString(html, "<p>x</p>");
        assertThrows(IllegalArgumentException.class, () -> service.submitForChatRun("work/a.html", "b.exe", null));
        var separator = assertThrows(IllegalArgumentException.class, () -> service.submitForChatRun("work/a.html", "../evil.html", null));
        assertTrue(separator.getMessage().contains("路径分隔符"), separator.getMessage());
        assertThrows(IllegalArgumentException.class, () -> service.submitForChatRun(" ", null, null));
    }

    @Test
    void rejectsOversizedFileAndPerTurnLimit() throws Exception {
        Path big = workspace(agentId).resolve("work").resolve("big.txt");
        if (!Files.exists(big)) {
            try (var output = Files.newOutputStream(big)) {
                output.write(new byte[10 * 1024 * 1024 + 1]);
            }
        }
        var oversized = assertThrows(IllegalArgumentException.class, () -> service.submitForChatRun("work/big.txt", null, null));
        assertTrue(oversized.getMessage().contains("10 MB"), oversized.getMessage());
        // 单轮 ≤10 个（按 run_id 计数）：预置 10 条后第 11 个拒绝
        Path small = workspace(agentId).resolve("work").resolve("small.md");
        Files.writeString(small, "# small");
        for (int i = 0; i < 10; i++) {
            jdbc.update("INSERT INTO pm_agent_deliverable(id,agent_id,run_id,message_id,filename,content_type,size_bytes,sha256,description,content,created_by,created_at) "
                            + "VALUES (?,?,?,NULL,?, 'text/markdown', 1, ?, NULL, X'61', 'owner', ?)",
                    "del-" + i, agentId, chatRunId, "f" + i + ".md", "a".repeat(64), LocalDateTime.of(2026, 11, 28, 9, 0));
        }
        var limit = assertThrows(IllegalArgumentException.class, () -> service.submitForChatRun("work/small.md", null, null));
        assertTrue(limit.getMessage().contains("上限"), limit.getMessage());
    }

    @Test
    void requiresSingleActiveChatTurn() throws Exception {
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED' WHERE id=?", chatRunId);
        assertThrows(IllegalArgumentException.class, () -> service.submitForChatRun("work/a.md", null, null));
    }

    // ---- 夹具 ----

    /** 迁移脚本含权限与字典种子；先建最小结构（同 AgentConversationServiceTest）。 */
    private void createPermissionTables() {
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100),UNIQUE(role_id,permission_code))");
        jdbc.update("INSERT INTO sys_role VALUES (1,'SUPER_ADMIN')");
        jdbc.execute("CREATE TABLE dict(id BIGINT AUTO_INCREMENT PRIMARY KEY, dict_type VARCHAR(64), dict_desc VARCHAR(128), enum_code VARCHAR(128), enum_desc VARCHAR(256), parent_code VARCHAR(128), root_code VARCHAR(128), sort_order INT DEFAULT 0, create_time DATETIME DEFAULT CURRENT_TIMESTAMP, create_by VARCHAR(64), modify_time DATETIME, delete_time DATETIME, delete_by VARCHAR(64), is_delete TINYINT DEFAULT 0, version INT DEFAULT 0, remark VARCHAR(512))");
        jdbc.update("INSERT INTO dict(dict_type,enum_code,enum_desc) VALUES ('agentPosition','OPS','运维')");
    }

    private static String sha256(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    private void insertAgent() {
        jdbc.update("INSERT INTO pm_agent_definition(id,name,configuration_json,enabled,owner_name,version,created_at,updated_at) VALUES (?,?,?,1,'owner',0,?,?)",
                agentId, "员工", "{}", LocalDateTime.of(2026, 11, 28, 8, 0), LocalDateTime.of(2026, 11, 28, 8, 0));
    }

    private String insertDutyTask() {
        jdbc.update("INSERT INTO pm_agent_task(id,agent_id,request_key,request_hash,specification_json,requested_by,schedule_mode,zone_id,misfire_policy,schedule_enabled,version,created_at,updated_at) "
                        + "VALUES ('task-duty',?, 'duty','hash','{}','owner','MANUAL','Asia/Shanghai','RUN_ONCE',0,0,?,?)",
                agentId, LocalDateTime.of(2026, 11, 28, 8, 0), LocalDateTime.of(2026, 11, 28, 8, 0));
        return "task-duty";
    }

    private String insertChatRun(String taskId) {
        jdbc.update("INSERT INTO pm_agent_run(id,task_id,agent_id,trigger_key,requested_by,configuration_json,specification_json,provider_binding_json,"
                        + "status,step_count,elapsed_millis,cancel_requested,version,created_at,updated_at,interaction,conversation_id,message_id) "
                        + "VALUES ('run-chat',?,?,?, 'owner','{}','{}','{}','RUNNING',0,0,0,0,?,?,'CHAT',NULL,NULL)",
                taskId, agentId, "chat:trigger", LocalDateTime.of(2026, 11, 28, 8, 30), LocalDateTime.of(2026, 11, 28, 8, 30));
        return "run-chat";
    }
}
