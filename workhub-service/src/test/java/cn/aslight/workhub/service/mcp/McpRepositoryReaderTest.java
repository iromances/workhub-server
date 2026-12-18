package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.intake.GitlabRepositoryService;
import cn.aslight.workhub.service.intake.GitlabSnapshotService;
import cn.aslight.workhub.service.runtime.InstanceDirectories;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class McpRepositoryReaderTest {
    private static final String READ = "read_repository_text_file";
    private static final String LIST = "list_repository_files";
    private static final String SEARCH = "search_repository_text";
    private static final String PROJECT = "team/api";
    private static final String SHA = "a".repeat(12) + "13812345678" + "b".repeat(17);
    private static final String DEPLOYED = "d".repeat(40);
    private final ObjectMapper json = new ObjectMapper();
    private final BusinessLineMapper lines = mock(BusinessLineMapper.class);
    private final GitlabSnapshotService git = mock(GitlabSnapshotService.class);
    private final GitlabRepositoryService repos = mock(GitlabRepositoryService.class);
    private final RepositoryBranchResolver branches = mock(RepositoryBranchResolver.class);
    private final McpRolePolicyService roles = mock(McpRolePolicyService.class);
    private McpRuntimeService runtime;
    private Path tree, docs;
    @TempDir Path root;

    @BeforeEach void init() throws Exception {
        tree = Files.createDirectories(root.resolve("tree"));
        Files.writeString(tree.resolve("App.java"), "class Example { /* 13812345678 */ }");
        Files.createDirectories(tree.resolve(".git"));
        Files.writeString(tree.resolve(".git/config"), "Example forbidden");
        docs = Files.createDirectories(root.resolve("repos/engineering/playbook/docs/业务线"));
        var dirs = new InstanceDirectories(root.resolve("repos").toString(), root.resolve("standards").toString(),
                root.resolve("docs").toString(), "", "engineering/playbook", "");
        var files = new RepositoryFileService("@repositories", dirs, null);
        when(lines.findAll(null)).thenReturn(List.of(line("BL1","team"), line("BL2","TEAM/Nested/")));
        var resources = mock(McpResourceService.class);
        when(resources.catalog()).thenReturn(new McpCatalogResponse(
                List.of(Map.of("code","BL1","name","业务一","gitlabGroupName","team","enabled",true),
                        Map.of("code","BL2","name","业务二","gitlabGroupName","team/nested","enabled",true)),
                List.of(Map.of("code","LIVE","enabled",true,"production",true)),
                List.of(), List.of(), Map.of("projectPlaybookPath", docs.toString()), Map.of()));
        var governance = mock(McpGovernanceConfigService.class);
        var config = new McpGovernanceConfigEntity();
        config.setExternalMcpEnabled(true);
        when(governance.getEntity()).thenReturn(config);
        grant(false);
        runtime = new McpRuntimeService(resources, null, repos);
        runtime.setRepositoryFileService(files);
        runtime.setRepositoryReader(new McpRepositoryReader(lines, branches, git, files, repos));
        runtime.setMcpAuthorizationService(new McpAuthorizationService(governance, roles, new McpCapabilityCatalog()));
        runtime.setMcpExternalOutputMasker(new McpExternalOutputMasker(governance));
        runtime.setGatewayAuditLogger(new McpAuditLogger(json, root.resolve("audit.jsonl")));
        when(branches.resolve("BL1","TEST",false,PROJECT,1L,null)).thenReturn(
                new RepositoryBranchResolver.Selection("dev/1","REQUIREMENT",DEPLOYED));
        when(branches.resolve("BL1","PROD",true,PROJECT,null,null)).thenReturn(
                new RepositoryBranchResolver.Selection("master","PRODUCTION_DEFAULT",null));
        when(git.withSnapshot(eq(PROJECT), anyString(), anyBoolean(), any())).thenAnswer(inv -> {
            GitlabSnapshotService.Reader<?> reader = inv.getArgument(3);
            return reader.read(new GitlabSnapshotService.Snapshot(tree, SHA, Instant.now(), Instant.EPOCH, "REUSED"));
        });
        login(McpCallerContext.CallerType.EXTERNAL_PAT);
    }

    private static BusinessLineEntity line(String code, String group) {
        var item = new BusinessLineEntity();
        item.setEnabled(true);
        item.setBusinessLineCode(code);
        item.setGitlabGroupName(group);
        item.setSupportedEnvironments("TEST,PROD,LIVE");
        return item;
    }

    private void grant(boolean prod) {
        when(roles.evaluateForUser(eq(1L), eq("dev"), any())).thenReturn(new McpRolePolicyService.EffectiveRoleGrant(
                true, List.of(), List.of(), Set.of(READ, LIST, SEARCH, "get_business_line_context"), false, Set.of("BL1"), prod));
    }

    private void login(McpCallerContext.CallerType type) {
        var auth = UsernamePasswordAuthenticationToken.authenticated("dev", null, List.of());
        auth.setDetails(new McpCallerContext(type, McpCallerContext.ClientTier.INTERNAL_CLIENT, 1L, "dev","dev",
                List.of(),List.of(),"test","test",1L));
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    private JsonNode call(String tool, Object... pairs) throws Exception {
        var args = json.createObjectNode().put("businessLineCode","BL1").put("environmentCode","TEST")
                .put("projectPath", PROJECT).put("intakeId",1).put("path","App.java");
        for (int i=0; i<pairs.length; i+=2) {
            String name = (String) pairs[i];
            if (pairs[i+1] == null) args.remove(name);
            else args.set(name, json.valueToTree(pairs[i+1]));
        }
        var req = json.createObjectNode().put("jsonrpc","2.0").put("id",1).put("method","tools/call");
        var params = req.putObject("params").put("name",tool);
        params.set("arguments",args);
        String modern = "2026-07-28";
        if (LIST.equals(tool)) params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion",modern)
                .putObject("io.modelcontextprotocol/clientCapabilities");
        var response = runtime.handleHttp(req.toString(), LIST.equals(tool) ? modern : "2025-11-25", "tools/call", tool);
        assertEquals(200, response.status(), response.body());
        return json.readTree(response.body()).path("result");
    }

    private JsonNode value(JsonNode result) throws Exception {
        assertFalse(result.path("isError").asBoolean(), result::toString);
        return json.readTree(result.at("/content/0/text").asText());
    }

    @Test void realRuntimeRegistersBothProtocolsAndPreservesShaWhileMaskingSource() throws Exception {
        var tools = json.readTree(runtime.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).at("/result/tools");
        assertTrue(tools.toString().contains("expectedSha"));
        assertFalse(tools.toString().contains("sync_gitlab_group_repositories"));
        var result = value(call(READ));
        assertEquals(SHA, result.at("/revision/commitSha").asText());
        assertEquals("dev/1", result.at("/revision/branch").asText());
        assertFalse(result.at("/revision/matchesDeployment").asBoolean(true));
        assertTrue(result.path("content").asText().contains("Example"));
        assertFalse(result.path("content").asText().contains("13812345678"));
        assertFalse(result.toString().contains(tree.toString()));
        login(McpCallerContext.CallerType.EXTERNAL_OAUTH);
        assertEquals(1, value(call(LIST,"path",".","expectedSha",SHA)).path("entries").size());
        var matches = value(call(SEARCH,"path",".","keyword","Example")).path("matches");
        assertEquals(1, matches.size());
        assertEquals("App.java", matches.get(0).path("path").asText());
        String audit = Files.readString(root.resolve("audit.jsonl"));
        assertTrue(audit.contains(SHA));
        assertFalse(audit.contains("Example"));
        verify(git, times(3)).withSnapshot(eq(PROJECT), eq("dev/1"), eq(false), any());
    }

    @Test void deniedBeforeGitAndAliasesCannotBypassScope() throws Exception {
        for (var result : List.of(call(READ,"businessLineCode","BL2","businessLine","BL1","targetKey","public"),
                call(READ,"projectPath","team/nested/app"),call(READ,"projectPath","team-other/app"),
                call(READ,"environmentCode","PROD","environment","TEST"),call(READ,"environmentCode","LIVE"),
                call(READ,"environmentCode","NOENV"),call(READ,"path","../.git/config"),
                call(READ,"path","C:\\workhub\\App.java"),call(READ,"expectedSha","abc"),
                call(READ,"projectPath",null,"path",root.resolve("repos/team/api/App.java").toString()))) {
            assertTrue(result.path("isError").asBoolean(), result::toString);
        }
        verifyNoInteractions(branches, git);
        grant(true);
        var prod = value(call(READ,"environmentCode","PROD","intakeId",null));
        assertEquals("master", prod.at("/revision/branch").asText());
        assertTrue(prod.at("/revision/deploymentSha").isNull());
    }

    @Test void changedRevisionAndRemoteFailureDoNotReturnStaleContent() throws Exception {
        var changed = call(READ, "expectedSha", DEPLOYED);
        assertTrue(changed.path("isError").asBoolean());
        assertTrue(changed.toString().contains("REVISION_CHANGED"));
        assertTrue(changed.toString().contains(SHA));
        assertFalse(changed.toString().contains("Example"));
        doThrow(new GitlabSnapshotService.SnapshotException("REMOTE_UNAVAILABLE","远端不可用"))
                .when(git).withSnapshot(eq(PROJECT), anyString(), anyBoolean(), any());
        assertTrue(call(READ).toString().contains("REMOTE_UNAVAILABLE"));
    }

    @Test void discoveryAndExplicitLegacyDocumentsUseActualBusinessLine() throws Exception {
        when(repos.listGroupProjectSystems("BL1")).thenReturn(List.of(
                new GitlabRepositoryService.GitlabProjectSystem("Api","api",PROJECT,null),
                new GitlabRepositoryService.GitlabProjectSystem("App","app","team/nested/app",null)));
        var context = value(call("get_business_line_context","businessLine","BL1","includeRepositories",true));
        assertEquals(List.of(PROJECT), json.convertValue(context.path("projectPaths"),List.class));
        Path allowed = Files.createDirectories(docs.resolve("BL1-业务一")).resolve("doc.md");
        Path denied = Files.createDirectories(docs.resolve("BL2-业务二")).resolve("doc.md");
        Files.writeString(allowed,"ok");
        Files.writeString(denied,"hidden");
        assertEquals("ok", value(call(READ,"projectPath",null,"path",allowed.toString())).path("content").asText());
        assertTrue(call(READ,"projectPath",null,"path",denied.toString()).path("isError").asBoolean());
        assertTrue(call(READ,"projectPath",null,"path",docs.toString()).path("isError").asBoolean());
        verifyNoInteractions(branches, git);
    }

    @Test void internalTaskRemainsBoundToLocalPathAndNoSymlinksAreFollowed() throws Exception {
        Path outside = Files.writeString(root.resolve("outside.txt"), "Example outside");
        try {
            Files.createSymbolicLink(tree.resolve("linked"), outside);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException noLinkPrivilege) {
            org.junit.jupiter.api.Assumptions.abort("当前文件系统不能创建测试链接");
        }
        assertEquals(1, value(call(SEARCH,"path",".","keyword","Example")).path("matches").size());
        assertTrue(call(READ,"path","linked").path("isError").asBoolean());
        clear();
        Path internal = Files.writeString(root.resolve("repos/internal.txt"),"internal");
        assertEquals("internal", value(call(READ,"path",internal.toString())).path("content").asText());
        verify(git, times(2)).withSnapshot(eq(PROJECT), anyString(), anyBoolean(), any());
    }
}
