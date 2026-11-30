package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.intake.DevelopmentAnalysisDraft;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.model.project.ProjectDetailResponse;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.runtime.InstanceDirectories;
import cn.aslight.workhub.service.system.SysConfigService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkhubDocumentStoreTest {
    @TempDir Path home;
    private final SysConfigService config = mock(SysConfigService.class);
    private final ObjectMapper json = new ObjectMapper();
    private InstanceDirectories paths;
    private WorkhubDocumentStore store;
    private ProjectKnowledgeBaseService service;
    private JdbcTemplate db;
    private DataSourceTransactionManager manager;
    private final ProjectDetailResponse project = new ProjectDetailResponse(1L, "workhub", "工作台", null,
            "BL000000", "工作台", null, null, null, null, null);
    private final IntakeStructuredData input = json.readValue("""
            {"approvalCode":"202611280001","requirementName":"归档测试","fields":[],"attachmentSummaries":[]}
            """, IntakeStructuredData.class);

    @BeforeEach void setup() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var migration = new FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261128_160000__workhub_requirement_documents.sql");
        new ResourceDatabasePopulator(migration, new FileSystemResource(migration.getFile().getParentFile().toPath().resolve("V20261129_010000__workhub_requirement_number.sql"))).execute(ds);
        db = new JdbcTemplate(ds);
        manager = new DataSourceTransactionManager(ds);
        paths = new InstanceDirectories(home.resolve("repos").toString(), home.resolve("standards").toString(),
                home.resolve("docs-cache").toString(), home.resolve("materials").toString(), "engineering/agents-playbook", "");
        store = new WorkhubDocumentStore(paths, ds, manager);
        service = new ProjectKnowledgeBaseService(config, mock(AttachmentService.class), json, manager, paths, store);
    }

    @Test void productionWritePathsSurviveCacheLossAndRetainPriorVersions() throws Exception {
        var intake = new IntakeRecordEntity();
        intake.setId(17L);
        intake.setRawContent("第一版原文");
        var note = service.upsertRequirementIterationNote(intake, input, project);
        assertTrue(note.written(), note.failureReason());
        var draft = json.readValue("""
                {"summary":"确认结果","sddDocuments":{"sddProposal":"范围","sddDesign":"设计","sddTasks":"任务"}}
                """, DevelopmentAnalysisDraft.class);
        var location = service.publishConfirmedAnalysis(intake, input, project, 1L, draft, "user", "now");
        service.publishSddDocuments(intake, input, project, 1L, draft, "user", "now");
        assertTrue(Files.readString(location.wikiFolderPath().resolve("design.md")).contains("设计"));
        try (var files = Files.walk(paths.documents)) {
            for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
        }
        service.materializeFolder(location);
        assertTrue(Files.readString(location.wikiPath()).contains("确认结果"));
        Files.writeString(location.rawPath(), "损坏");
        service.materializeFolder(location);
        assertTrue(Files.readString(location.rawPath()).contains("第一版原文"));
        assertEquals(note.rawRelativePath(), service.upsertRequirementIterationNote(intake, input, project).rawRelativePath());
        intake.setRawContent("第二版原文");
        assertNotEquals(note.rawRelativePath(), service.upsertRequirementIterationNote(intake, input, project).rawRelativePath());
        assertTrue(Files.readString(paths.documents.resolve(note.rawRelativePath())).contains("第一版原文"));
    }

    @Test void generatedNumbersSurviveRetriesAndCacheMigrationPreservesBytes() throws Exception {
        String code = store.requirementCode(99L, null);
        assertEquals(4, UUID.fromString(code.substring(4)).version());
        assertEquals(code, store.requirementCode(99L, "后续审批号"));
        Path old = paths.documents.resolve("docs/业务线/BL000012-工作台/需求迭代/项目/2026/INTAKE-99-名称/tasks.md");
        byte[] content = "旧规格".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        store.update(() -> { store.save(old, content); return null; });
        store.migrateLegacyPaths();
        store.migrateLegacyPaths();
        assertEquals(java.util.List.of("需求/" + code + "-名称/tasks.md"), store.listPlatformDocuments("", 0, 10));
        assertEquals("旧规格", store.readPlatformDocument("需求/" + code + "-名称/tasks.md", 0, 100).get("content"));
    }

    @Test void authorizedMcpFileReadRestoresTheCommittedCopy() throws Exception {
        Path file = paths.documents.resolve("BL000000-工作台/研发评估.md");
        store.update(() -> { store.save(file, "已确认".getBytes(java.nio.charset.StandardCharsets.UTF_8)); return null; });
        Files.delete(file);
        var denied = new cn.aslight.workhub.service.mcp.RepositoryFileService("@repositories", paths, store);
        assertThrows(IllegalArgumentException.class, () -> denied.readTextFile(file.toString(), null));
        assertFalse(Files.exists(file));
        var allowed = new cn.aslight.workhub.service.mcp.RepositoryFileService(paths.documents.toString(), paths, store);
        assertEquals("已确认", allowed.readTextFile(file.toString(), null).get("content"));
    }

    @Test void concurrentInputsReuseTheSameImmutableVersion() throws Exception {
        IntakeRecordEntity intake = new IntakeRecordEntity();
        intake.setId(5L);
        intake.setRawContent("并发归档");
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> service.upsertRequirementIterationNote(intake, input, project));
            var second = pool.submit(() -> service.upsertRequirementIterationNote(intake, input, project));
            var note = first.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(note.written(), note.failureReason());
            assertEquals(note.rawRelativePath(), second.get(10, java.util.concurrent.TimeUnit.SECONDS).rawRelativePath());
        }
    }

    @Test void platformArchiveMcpReadsOnlyRegisteredDocumentsAndRestoresBinaryChunks() throws Exception {
        var resources = mock(cn.aslight.workhub.service.mcp.McpResourceService.class);
        when(resources.catalog()).thenReturn(new cn.aslight.workhub.model.mcp.McpCatalogResponse(
                java.util.List.of(), java.util.List.of(), java.util.List.of(), java.util.List.of(),
                java.util.Map.of(), java.util.Map.of()));
        var runtime = new cn.aslight.workhub.service.mcp.McpRuntimeService(resources, null, null);
        runtime.configureDocumentArchive(store, "@repositories,@workhub-docs");
        Path dir = paths.documents.resolve("BL000000-工作台");
        Path target = dir.resolve("需求/REQ-demo/截图.png");
        store.update(() -> { store.save(target, new byte[]{0, 1, 2}); return null; });
        Files.delete(target);
        var result = json.readTree(runtime.handle("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_workhub_documents","arguments":{"prefix":"需求/"}}}
                """));
        assertTrue(result.at("/result/content/0/text").asText().contains("REQ-demo/截图.png"));
        String rpc = """
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"read_workhub_document","arguments":{"path":"需求/REQ-demo/截图.png","offset":"1","maxBytes":"1"}}}
                """;
        var chunk = json.readTree(json.readTree(runtime.handle(rpc)).at("/result/content/0/text").asText());
        assertEquals("AQ==", chunk.path("content").asText());
        assertEquals(2, chunk.path("nextOffset").asInt());
        assertArrayEquals(new byte[]{0, 1, 2}, Files.readAllBytes(target));
        Files.writeString(dir.resolve("本地.log"), "仅在磁盘");
        assertThrows(IllegalArgumentException.class, () -> store.readPlatformDocument("本地.log", 0, 100));
        assertThrows(IllegalArgumentException.class, () -> store.readPlatformDocument("../其他业务线/文件", 0, 100));
        runtime.configureDocumentArchive(store, "@repositories");
        assertTrue(json.readTree(runtime.handle(rpc)).toString().contains("isError"));
    }

    @Test void rolledBackDocumentDoesNotAppearOnDiskOrInDatabase() {
        Path target = paths.documents.resolve("document.md");
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            store.update(() -> { store.save(target, new byte[]{1}); return null; });
            status.setRollbackOnly();
        });
        assertFalse(Files.exists(target));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pm_workhub_document", Integer.class));
    }

    @Test void historicalDocumentsImportedOnceWithoutOverwritingCurrentVersion() throws Exception {
        Path relative = Path.of("业务线/BL000012-工作台/需求迭代/平台/2026/示例/研发评估.md");
        Path old = home.resolve("legacy/docs");
        Files.createDirectories(old.resolve(relative).getParent());
        Files.writeString(old.resolve(relative), "历史文档");
        var importer = new LegacyWorkhubDocumentImport(config, store, paths);
        importer.importFrom(old);
        Path target = paths.documents.resolve("BL000000-工作台/需求/示例/研发评估.md");
        assertEquals("历史文档", Files.readString(target));
        store.update(() -> { store.save(target, "修订文档".getBytes(java.nio.charset.StandardCharsets.UTF_8)); return null; });
        importer.importFrom(old);
        Files.delete(target);
        store.refresh(target, false);
        assertEquals("修订文档", Files.readString(target));
        assertEquals("历史文档", Files.readString(old.resolve(relative)));
    }
}
