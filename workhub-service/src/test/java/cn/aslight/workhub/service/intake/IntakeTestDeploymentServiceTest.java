package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.*;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.intake.*;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.*;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.agent.*;
import cn.aslight.workhub.service.system.SysConfigService;
import com.sun.net.httpserver.HttpServer;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;
import tools.jackson.databind.ObjectMapper;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 真实发布入口的环境边界、参数、分支复用与一次提交语义。 */
class IntakeTestDeploymentServiceTest {
    final ObjectMapper json = new ObjectMapper();
    final IntakeTestDeploymentMapper mapper = mock(IntakeTestDeploymentMapper.class);
    final IntakeMapper intakes = mock(IntakeMapper.class);
    final DevelopmentAnalysisMapper analyses = mock(DevelopmentAnalysisMapper.class);
    final BusinessLineMapper lines = mock(BusinessLineMapper.class);
    final SysConfigService configs = mock(SysConfigService.class);
    final AgentJenkinsPolicy policies = mock(AgentJenkinsPolicy.class);
    final AgentJenkinsClient jenkins = mock(AgentJenkinsClient.class);
    final AgentGitLabClient gitlab = mock(AgentGitLabClient.class);
    final Map<String, Row> rows = new LinkedHashMap<>();
    final String sha = "a".repeat(40), base = "b".repeat(40), merged = "c".repeat(40);
    final Binding binding = new Binding("test", "BL000011", "scs-saps", "scs/scs-saps", "jenkins",
            "http://localhost:1234/", "test-scs-saps", "TEST", "test-scs-server", "10.10.116.43", "master", true);
    final AgentGitLabClient.Target repo = new AgentGitLabClient.Target(URI.create("http://localhost:9876/"),1,"scs/scs-saps","fake");
    IntakeTestDeploymentService service;

    @BeforeEach void setup() {
        service = new IntakeTestDeploymentService(mapper,intakes,analyses,lines,configs,policies,jenkins,gitlab,json);
        for (long id : List.of(277L,278L)) {
            var intake = new IntakeRecordEntity(); intake.setId(id); intake.setBusinessLineCode("BL000011");
            intake.setDevelopmentBranchName("feature/req-"+id); intake.setDemandStatus("测试中"); intake.setRequirementName("需求"+id);
            when(intakes.findById(id)).thenReturn(intake);
            var analysis = new DevelopmentAnalysisEntity();
            analysis.setDraftJson("{\"workItems\":[{\"systemTags\":[\"scs-saps\"]}]}");
            when(analyses.findLatestByIntakeId(id)).thenReturn(analysis);
            when(gitlab.branch(repo,"feature/req-"+id)).thenReturn(new AgentGitLabClient.Branch("feature/req-"+id,sha,false,false));
        }
        var line = new BusinessLineEntity(); line.setEnabled(true); line.setGitlabGroupName("scs");
        when(lines.findByCode("BL000011")).thenReturn(line);
        when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(binding)));
        when(configs.findPlainValues("gitlab.global")).thenReturn(Map.of("webApiUrl", "http://localhost:9876/", "accessToken", "fake"));
        when(configs.requireSecretValue("jenkins.credentials","token")).thenReturn("fake");
        when(policies.current()).thenReturn(new AgentJenkinsPolicy.Policy(List.of(new AgentJenkinsPolicy.Instance(
                "jenkins","Jenkins",binding.baseUrl(),"tester","jenkins.credentials","token",true)),List.of()));
        when(gitlab.resolve(any(),eq("scs/scs-saps"),eq("fake"))).thenReturn(repo);
        when(gitlab.branch(repo,"master")).thenReturn(new AgentGitLabClient.Branch("master",base,true,true));
        when(jenkins.testJobDefinition(any())).thenReturn(json.readTree("""
            {"fullName":"test-scs-saps","buildable":true,"property":[{"parameterDefinitions":[
             {"name":"deploy_test_env","choices":["test-scs-server"]},
             {"name":"project_branch"},{"name":"thctay_public_branch"}]}]}
            """));
        when(mapper.insert(any())).thenAnswer(call -> {
            Row row=call.getArgument(0);
            if(rows.values().stream().anyMatch(r -> row.activeKey().equals(r.activeKey()))) throw new DuplicateKeyException("active");
            rows.put(row.id(),row); return 1;
        });
        when(mapper.find(anyString())).thenAnswer(call -> rows.get(call.getArgument(0)));
        when(mapper.update(any())).thenAnswer(call -> { Row row=call.getArgument(0);rows.put(row.id(),row);return 1; });
        when(mapper.claim(anyString())).thenAnswer(call -> {
            Row r=rows.get(call.getArgument(0));
            if(!"PENDING".equals(r.status()))return 0;
            rows.put(r.id(),new Row(r.id(),r.intakeId(),r.activeKey(),r.planJson(),"PREPARING",null,null,null,null,null,r.requestedBy(),null,null));
            return 1;
        });
        when(mapper.pending()).thenAnswer(call -> rows.values().stream().filter(r -> Set.of("PENDING","QUEUED","RUNNING").contains(r.status())).toList());
        when(jenkins.submit(any(),any())).thenReturn(45L);
    }
    Request single() { return new Request("test",List.of(277L),null); }

    @Test void oldJsonAndExplicitPublicFreeBindingsRemainUsable() {
        var old = json.readValue("""
                {"bindingId":"test","intakeIds":[277]}
                """, Request.class);
        assertEquals(single(),old);
        var confirm = json.readValue("""
                {"testOwnerUserName":"tester","environmentCode":"TEST","forceConfirm":false,"skipAiReview":true,
                 "createZentaoTestTask":true,"triggerJenkins":true,"actualEffort":"8h","actualCompletedTime":"2026/12/31",
                 "occurredAt":"2026/12/31","testDeployments":[
                    {"bindingId":"order-53","intakeIds":[771],"sourceBranch":"feature/req-771","publicBranches":{"thctay_public_branch":"master"}},
                    {"bindingId":"pay-sit","intakeIds":[771,772],"sourceBranch":"fix/payment","mergeBranch":"test/pay",
                     "publicBranches":{"CORE":"feature/shared","PAY_PUBLIC":"main"}}]}
                """,IntakeSubmitTestConfirmRequest.class);
        assertEquals(2,confirm.getTestDeployments().size());
        assertFalse(confirm.getTestDeployments().getFirst().retryOriginal());
        assertEquals("test/pay",confirm.getTestDeployments().getLast().mergeBranch());
        assertEquals(List.of(771L,772L),confirm.getTestDeployments().getLast().intakeIds());
        var legacy = json.readValue("""
                {"binding":{"id":"test","businessLineCode":"BL000011","systemName":"scs-saps","projectPath":"scs/scs-saps",
                "instanceId":"jenkins","baseUrl":"http://localhost:1234/","jobName":"test-scs-saps","environmentCode":"TEST",
                "deployTarget":"test-scs-server","serverAddress":"10.10.116.43","publicBranch":"master","enabled":true},
                "branch":"feature/req-277","sources":[]}
                """,Plan.class);
        assertNull(legacy.choice());
        assertEquals(binding,legacy.binding());
        assertEquals("master",IntakeTestDeployment.parameters(legacy).get("thctay_public_branch"));
        var plain = json.readValue("""
                {"id":"test","businessLineCode":"BL000011","systemName":"scs-saps","projectPath":"scs/scs-saps",
                "instanceId":"jenkins","baseUrl":"http://localhost:1234/","jobName":"test-scs-saps","environmentCode":"TEST",
                "deployTarget":"test-scs-server","serverAddress":"10.10.116.43","enabled":true,
                "jobParameters":{"publicBranches":{}},"policy":{"healthStage":"Check"}}
                """,Binding.class);
        IntakeTestDeploymentService.validateBinding(plain);
        assertTrue(IntakeTestDeployment.publicBranchParameters(plain).isEmpty());
        assertFalse(plain.policy().allowAdditional());
    }

    private Binding middle(String group) {
        var policy = new ReleasePolicy(List.of("BL000011"), false, group, 0, Map.of(), "应用健康检查");
        return new Binding("mid-sit","BL000002","pay","payments/pay","jenkins",binding.baseUrl(),
                "test-pay","SIT","sit-pay","","master",true,"K8S",
                new JobParameters("BRANCH","NAMESPACE",Map.of("PAY_PUBLIC","master"),Map.of()),policy);
    }

    private final AgentGitLabClient.Target midRepo = new AgentGitLabClient.Target(URI.create("http://localhost:9876/"),
            2, "payments/pay", "fake");

    private void configureMiddle(String group) {
        var mid = middle(group);
        var line = new BusinessLineEntity();
        line.setEnabled(true);
        line.setGitlabGroupName("payments");
        line.setSupportedEnvironments("SIT,PROD");
        when(lines.findByCode("BL000002")).thenReturn(line);
        when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(binding,mid)));
        when(gitlab.resolve(any(),eq("payments/pay"),eq("fake"))).thenReturn(midRepo);
        when(gitlab.branch(midRepo,"fix/payment")).thenReturn(new AgentGitLabClient.Branch("fix/payment",merged,false,false));
        var primaryJob = jenkins.testJobDefinition(null);
        var midJob = json.readTree("""
                {"fullName":"test-pay","buildable":true,"property":[{"parameterDefinitions":[
                  {"name":"BRANCH"},{"name":"NAMESPACE","choices":["sit-pay"]},
                  {"name":"PAY_PUBLIC","choices":["master","feature/shared"]},{"name":"CHECK_ONLY"},{"name":"FORCE_DEPLOY"}]}]}
                """);
        when(jenkins.testJobDefinition(any())).thenAnswer(call ->
                call.<AgentJenkinsClient.Target>getArgument(0).jobSegments().contains("test-pay") ? midJob : primaryJob);
    }

    private Request middleRequest() {
        return new Request("mid-sit",List.of(),null,"fix/payment",null,Map.of("PAY_PUBLIC","feature/shared"),false);
    }

    @Test void authorizedAdditionalSystemsAndUnboundTagsDoNotGrantCrossLineAccess() {
        configureMiddle(null);
        analyses.findLatestByIntakeId(277L).setDraftJson("""
                {"workItems":[{"systemTags":["scs-saps","unbound","scs-saps"]}]}""");
        var catalog = service.catalog(277L);
        assertEquals(List.of("scs-saps","unbound"),catalog.systems());
        assertEquals(List.of(binding,middle(null)),catalog.bindings());
        intakes.findById(277L).setBusinessLineCode("BL000003");
        assertTrue(service.bindings(277L).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> service.submit(277L,middleRequest(),"dev"));
        verify(mapper,never()).insert(any());
    }

    @Test void rejectsTheWholeBatchBeforeWritingWhenAnItemIsInvalid() {
        configureMiddle(null);
        for (Request invalid : List.of(single(),new Request("missing",List.of(),null),
                new Request("mid-sit",List.of(),null,"fix/payment",null,Map.of("NAMESPACE","prod"),false),
                new Request("mid-sit",List.of(),null,"fix/payment",null,Map.of("PAY_PUBLIC","not-allowed"),false),
                new Request("mid-sit",List.of(),null,"master",null,null,false),
                new Request("mid-sit",List.of(),null,"fix/payment","test/workhub-other",null,false),
                new Request("mid-sit",List.of(),null,"fix/payment","main",null,false))) {
            assertThrows(IllegalArgumentException.class,() -> service.submitBatch(277L,List.of(single(),invalid),"dev"));
        }
        verify(mapper,never()).insert(any());
        verify(mapper,never()).lockCycle(any(),any());
        verify(jenkins,never()).submit(any(),any());
        verify(gitlab,never()).createTestBranch(any(),any(),any());
    }

    @Test void existingTestBranchMustBeUnprotectedAndStableThroughPreparation() {
        var request = new Request("test",List.of(),null,null,"test/team",null,false);
        String name = "test/team";
        for (var target : List.of(new AgentGitLabClient.Branch(name,base,true,false),
                new AgentGitLabClient.Branch(name,base,false,true))) {
            when(gitlab.branch(repo,name)).thenReturn(target);
            assertThrows(IllegalArgumentException.class, () -> service.submit(277L,request,"dev"));
        }
        when(gitlab.branch(repo,name)).thenReturn(new AgentGitLabClient.Branch(name,base,false,false),
                new AgentGitLabClient.Branch(name,merged,false,false));
        var original = service.submit(277L,request,"dev");
        service.watch();
        assertEquals("FAILED",rows.get(original.id()).status());
        verify(gitlab,never()).mergeIntoExistingTestBranch(any(),any(),any(),any());
        verify(jenkins,never()).submit(any(),any());
        var before = new AgentGitLabClient.Branch(name,base,false,false);
        when(gitlab.branch(repo,name)).thenReturn(before,before,new AgentGitLabClient.Branch(name,merged,false,false));
        service.submit(277L,request,"dev");
        service.watch();
        verify(gitlab).mergeIntoExistingTestBranch(repo,"feature/req-277",name,sha);
        verify(jenkins).submit(any(),argThat(params -> name.equals(params.get("project_branch"))));
    }

    @Test void originalRetryRejectsAnUnmappedPublicAndLatestFixReadsNewCode() {
        var first = service.submit(277L,single(),"dev");
        when(jenkins.submit(any(), any())).thenThrow(mock(AgentJenkinsClient.SubmissionRejected.class));
        service.watch();
        assertThrows(IllegalArgumentException.class, () -> service.submit(277L,
                new Request("test", List.of(),first.id(),null,null,null,true),"dev"));
        when(gitlab.branch(repo,"feature/req-277")).thenReturn(new AgentGitLabClient.Branch("feature/req-277",merged,false,false));
        var fixed = service.submit(277L,new Request("test",List.of(),first.id()),"dev");
        assertEquals(merged,fixed.plan().expectedSha());
        assertEquals(first.id(),fixed.plan().previousId());
    }

    @Test void originalRetrySnapshotsBothRepositoriesAndRefusesPublicVersionDrift() {
        var policy = new ReleasePolicy(null,false,null,0,Map.of("thctay_public_branch","scs/public"),null);
        var mapped = new Binding(binding.id(),binding.businessLineCode(),binding.systemName(),binding.projectPath(),
                binding.instanceId(),binding.baseUrl(),binding.jobName(),"TEST",binding.deployTarget(),binding.serverAddress(),
                "master",true,"VM",null,policy);
        when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(mapped)));
        var shared = new AgentGitLabClient.Target(repo.baseUri(),3,"scs/public","fake");
        when(gitlab.resolve(any(),eq("scs/public"),any())).thenReturn(shared);
        when(gitlab.branch(shared,"master")).thenReturn(new AgentGitLabClient.Branch("master",base,true,true));
        var first = service.submit(277L,single(),"dev");
        when(jenkins.queue(any(),eq(45L),any())).thenReturn(new AgentJenkinsClient.QueueState("STARTED",45L,100L,true));
        when(jenkins.build(any(),eq(100L),any())).thenReturn(new AgentJenkinsClient.BuildState("FINISHED",100,"FAILURE",true,45L));
        service.watch();
        service.watch();
        assertEquals("FAILED", rows.get(first.id()).status());
        when(gitlab.branch(repo,"feature/req-277")).thenReturn(null);
        when(gitlab.branch(shared,"master")).thenReturn(new AgentGitLabClient.Branch("master",merged,true,true));
        var retry = service.submit(277L,new Request("test",List.of(),first.id(),null,null,null,true),"dev");
        String snapshot = retry.plan().branch();
        assertTrue(snapshot.startsWith("test/workhub-"));
        when(gitlab.branch(repo,snapshot)).thenReturn(new AgentGitLabClient.Branch(snapshot,sha,false,false));
        when(gitlab.branch(shared,snapshot)).thenReturn(new AgentGitLabClient.Branch(snapshot,base,false,false));
        service.watch();
        verify(gitlab).createTestBranch(repo,snapshot,sha);
        verify(gitlab).createTestBranch(shared,snapshot,base);
        verify(jenkins).submit(any(),eq(Map.of("project_branch",snapshot,"thctay_public_branch",snapshot,
                "deploy_test_env",binding.deployTarget())));
        when(jenkins.build(any(),eq(100L),any())).thenReturn(new AgentJenkinsClient.BuildState("FINISHED",100,"SUCCESS",true,45L));
        when(jenkins.repositoryRevision(any(),eq(100L),eq("scs/scs-saps"))).thenReturn(sha);
        when(jenkins.repositoryRevision(any(),eq(100L),eq("scs/public"))).thenReturn(merged);
        service.watch();
        assertEquals("VERSION_MISMATCH",rows.get(retry.id()).status());
        var observed = json.readValue(rows.get(retry.id()).planJson(), Plan.class);
        assertEquals(merged, observed.actualPublicShas().get("thctay_public_branch"));
        assertEquals(base, observed.choice().publicShas().get("thctay_public_branch"));
    }

    @Test void singleUsesRemoteDevelopmentBranchAndExplicitTestParameters() {
        var release=service.submit(277L,single(),"tester");
        assertEquals(sha,release.plan().expectedSha());
        verify(jenkins,never()).submit(any(),any());
        service.watch(); service.watch();
        verify(jenkins,times(1)).submit(any(),eq(Map.of("project_branch","feature/req-277",
                "deploy_test_env","test-scs-server","thctay_public_branch","master")));
        verify(gitlab,never()).createTestBranch(any(),any(),any());
    }

    @Test void activeAnalysisRejectsTestDeploymentBeforeCallingJenkins() {
        intakes.findById(277L).setAnalysisPhase("DEVELOPMENT");
        var error = assertThrows(IllegalArgumentException.class, () -> service.submit(277L, single(), "tester"));
        assertTrue(error.getMessage().contains("任务拆解中"));
        verify(mapper, never()).insert(any());
        verify(jenkins, never()).submit(any(), any());
    }

    @Test void rejectsProductionEnvironmentAndJob() {
        for (Binding bad : List.of(
                new Binding("test","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),"prod-scs-saps","TEST","test-scs-server","host","master",true),
                new Binding("test","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),"test-scs-saps","PROD","test-scs-server","host","master",true),
                // 目标名带 prod 的按生产对待，哪怕挂在 SIT 绑定下
                new Binding("sit","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),"test-scs-saps","SIT","prod-scs-server","host","master",true),
                // Job 定义与绑定不符（这里是 Job 名对不上）时不提交
                new Binding("sit","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),"sit-scs-saps","SIT","test-scs-server","host","master",true))) {
            when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(bad)));
            assertThrows(IllegalArgumentException.class,()->service.submit(277L,single(),"tester"));
        }
        // 最后一种要到核对 Job 定义时才被拒（Job 名对不上），所以只断言没有触发构建
        verify(jenkins,never()).submit(any(),any()); verify(mapper,never()).insert(any());
    }

    @Test void sitBindingWithMatchingPrefixSubmits() {
        Binding sit = new Binding("sit","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),
                "sit-scs-saps","SIT","sit-scs-server","10.10.116.43","master",true);
        when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(sit)));
        when(jenkins.testJobDefinition(any())).thenReturn(json.readTree("""
            {"fullName":"sit-scs-saps","buildable":true,"property":[{"parameterDefinitions":[
             {"name":"deploy_test_env","choices":["sit-scs-server"]},
             {"name":"project_branch"},{"name":"thctay_public_branch"}]}]}
            """));
        var release=service.submit(277L,new Request("sit",List.of(277L),null),"tester");
        service.watch(); service.watch();
        verify(jenkins,times(1)).submit(any(),eq(Map.of("project_branch","feature/req-277",
                "deploy_test_env","sit-scs-server","thctay_public_branch","master")));
        assertEquals("SIT",release.plan().binding().environmentCode());
    }

    @Test void blocksMixedProductionChoiceInJenkins() {
        when(jenkins.testJobDefinition(any())).thenReturn(json.readTree("""
            {"fullName":"test-scs-saps","buildable":true,"property":[{"parameterDefinitions":[
             {"name":"deploy_test_env","choices":["test-scs-server","prod-scs-server"]},
             {"name":"project_branch"},{"name":"thctay_public_branch"}]}]}
            """));
        assertThrows(IllegalArgumentException.class,()->service.submit(277L,single(),"tester"));
        verify(mapper,never()).insert(any());
    }

    @Test void rejectsMasterAsRequirementBranch() {
        intakes.findById(277L).setDevelopmentBranchName("master");
        assertThrows(IllegalArgumentException.class,()->service.submit(277L,single(),"tester"));
        verifyNoInteractions(jenkins);
    }

    @Test void duplicateSubmissionDoesNotBuildTwice() {
        service.submit(277L,single(),"tester");
        assertThrows(IllegalArgumentException.class,()->service.submit(277L,single(),"tester"));
        verify(jenkins,never()).submit(any(),any());
    }

    @Test void unknownSubmissionKeepsLockAndNeverResends() {
        when(jenkins.submit(any(),any())).thenThrow(new IllegalStateException("timeout"));
        var release=service.submit(277L,single(),"tester"); service.watch(); service.watch();
        assertEquals("UNKNOWN",rows.get(release.id()).status());
        assertNotNull(rows.get(release.id()).activeKey());
        verify(jenkins,times(1)).submit(any(),any());
    }

    @Test void mergesFromMasterAndBugFixReusesSameTestBranch() {
        var first=service.submit(277L,new Request("test",List.of(278L),null),"tester");
        assertTrue(first.plan().branch().startsWith("test/workhub-")); assertEquals(base,first.plan().baseSha());
        String branch=first.plan().branch();
        when(gitlab.branch(repo,branch)).thenReturn(null,new AgentGitLabClient.Branch(branch,merged,false,false));
        service.watch();
        verify(gitlab).createTestBranch(repo,branch,base);
        verify(gitlab).mergeIntoTestBranch(repo,"feature/req-277",branch,sha);
        verify(gitlab).mergeIntoTestBranch(repo,"feature/req-278",branch,sha);
        Row old=rows.get(first.id());
        rows.put(old.id(),new Row(old.id(),old.intakeId(),null,old.planJson(),"SUCCESS",45L,10L,null,merged,null,"tester",null,null));
        String fixed="d".repeat(40);
        when(gitlab.branch(repo,"feature/req-277")).thenReturn(new AgentGitLabClient.Branch("feature/req-277",fixed,false,false));
        var retry=service.submit(277L,new Request("test",List.of(278L),first.id()),"tester");
        assertEquals(branch,retry.plan().branch()); service.watch();
        verify(gitlab,times(1)).createTestBranch(any(),any(),any());
        verify(gitlab).mergeIntoTestBranch(repo,"feature/req-277",branch,fixed);
    }

    @Test void conflictStopsBeforeJenkinsAndDoesNotTouchMaster() {
        var release=service.submit(277L,new Request("test",List.of(278L),null),"tester");
        doThrow(new IllegalArgumentException("合并冲突")).when(gitlab).mergeIntoTestBranch(any(),any(),any(),any());
        service.watch(); assertEquals("FAILED",rows.get(release.id()).status());
        verify(jenkins,never()).submit(any(),any());
        verify(gitlab,never()).mergeIntoTestBranch(any(),any(),eq("master"),any());
    }

    @Test void queueAndActualRepositoryVersionAreVerified() {
        var release=service.submit(277L,single(),"tester");service.watch();
        when(jenkins.queue(any(),eq(45L),any())).thenReturn(new AgentJenkinsClient.QueueState("STARTED",45L,124L,true));
        when(jenkins.build(any(),eq(124L),any())).thenReturn(new AgentJenkinsClient.BuildState("FINISHED",124L,"SUCCESS",true,45L));
        when(jenkins.repositoryRevision(any(),eq(124L),eq("scs/scs-saps"))).thenReturn(base);
        service.watch(); assertEquals("VERSION_MISMATCH",rows.get(release.id()).status());
        assertEquals(base,rows.get(release.id()).actualSha());
    }

    final Binding k8s = new Binding("k8s","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),
            "test-k8s-scs-saps","TEST","test-scs","","master",true,
            IntakeTestDeployment.PLATFORM_K8S,new JobParameters("BRANCH","NAMESPACE",Map.of("SCS_PUBLIC_BRANCH","master"),Map.of()));
    final String k8sParameters = """
            {"name":"BRANCH"},
            {"name":"NAMESPACE","choices":["test-scs","sit-scs","dev-scs"]},
            {"name":"SCS_PUBLIC_BRANCH"},{"name":"CHECK_ONLY"},{"name":"FORCE_DEPLOY"}""";
    void k8sJob(Binding target,String definitions) {
        when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(target)));
        when(jenkins.testJobDefinition(any())).thenReturn(json.readTree("""
            {"fullName":"test-k8s-scs-saps","buildable":true,"property":[{"parameterDefinitions":[%s]}]}
            """.formatted(definitions)));
    }

    @Test void kubernetesBindingSubmitsMappedParametersWithSafetySwitchesOff() {
        k8sJob(k8s,k8sParameters);
        var release=service.submit(277L,new Request("k8s",List.of(277L),null),"tester");
        assertTrue(release.plan().binding().kubernetes());
        service.watch(); service.watch();
        verify(jenkins,times(1)).submit(any(),eq(Map.of("BRANCH","feature/req-277","NAMESPACE","test-scs",
                "SCS_PUBLIC_BRANCH","master","CHECK_ONLY","false","FORCE_DEPLOY","false")));
    }

    @Test void kubernetesBindingRequiresItsNamespaceAmongJobChoicesAndEveryMappedParameter() {
        for (String definitions : List.of(
                // 一个 Job 管多个命名空间：登记的命名空间不在选项内就不能提交
                k8sParameters.replace("\"test-scs\",",""),
                k8sParameters.replace("{\"name\":\"SCS_PUBLIC_BRANCH\"},",""),
                k8sParameters.replace("{\"name\":\"NAMESPACE\",\"choices\":[\"test-scs\",\"sit-scs\",\"dev-scs\"]}","{\"name\":\"NAMESPACE\"}"))) {
            k8sJob(k8s,definitions);
            assertThrows(IllegalArgumentException.class,()->service.submit(277L,new Request("k8s",List.of(277L),null),"tester"));
        }
        verify(jenkins,never()).submit(any(),any()); verify(mapper,never()).insert(any());
    }

    @Test void safetyParametersCannotBeReboundToBranchesOrTarget() {
        for (var params : List.of(
                new JobParameters("FORCE_DEPLOY","NAMESPACE", Map.of(), Map.of()),
                new JobParameters("BRANCH","CHECK_ONLY", Map.of(), Map.of()),
                new JobParameters("BRANCH","NAMESPACE", Map.of("FORCE_DEPLOY","true"), Map.of()))) {
            Binding bad = new Binding("k8s", k8s.businessLineCode(), k8s.systemName(), k8s.projectPath(), k8s.instanceId(),
                    k8s.baseUrl(), k8s.jobName(), k8s.environmentCode(), k8s.deployTarget(), "", k8s.publicBranch(),
                    true, k8s.platform(), params);
            assertThrows(IllegalArgumentException.class, () -> IntakeTestDeploymentService.validateBinding(bad));
        }
        verifyNoInteractions(jenkins);
    }

    @Test void oneSafeDefinitionCannotHideAnotherDefinitionsProductionChoices() {
        k8sJob(k8s, "{\"name\":\"NAMESPACE\",\"choices\":[\"test-scs\",\"prod-scs\"]}," + k8sParameters);
        assertThrows(IllegalArgumentException.class, () -> service.submit(277L, new Request("k8s", List.of(277L), null), "tester"));
        verify(jenkins, never()).submit(any(), any());
        verify(mapper, never()).insert(any());
    }

    @Test void bindingRejectsUnknownPlatformRenamedSafetySwitchAndDuplicatedParameter() {
        String branch="master";
        for (Binding bad : List.of(
                new Binding("k8s","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),"test-k8s-scs-saps","TEST","test-scs","",branch,true,
                        "DOCKER",k8s.jobParameters()),
                new Binding("k8s","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),"test-k8s-scs-saps","TEST","test-scs","",branch,true,
                        IntakeTestDeployment.PLATFORM_K8S,new JobParameters("BRANCH","NAMESPACE",Map.of(),Map.of("FORCE_DEPLOY","true"))),
                new Binding("k8s","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),"test-k8s-scs-saps","TEST","test-scs","",branch,true,
                        IntakeTestDeployment.PLATFORM_K8S,new JobParameters("BRANCH","NAMESPACE",Map.of("BRANCH",branch),Map.of())),
                // 容器任务必须声明环境参数名，否则会退回 deploy_test_env 这个旧参数名
                new Binding("k8s","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),"test-k8s-scs-saps","TEST","test-scs","",branch,true,
                        IntakeTestDeployment.PLATFORM_K8S,null))) {
            when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(bad)));
            assertThrows(IllegalArgumentException.class,()->service.submit(277L,new Request("k8s",List.of(277L),null),"tester"));
        }
        // 旧环境任务仍然必须有 serverAddress
        assertThrows(IllegalArgumentException.class,()->IntakeTestDeploymentService.validateBinding(
                new Binding("vm","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),"test-scs-saps","TEST","test-scs-server","",branch,true)));
        verifyNoInteractions(jenkins);
    }

    @Test void legacyBindingRoundTripsWithoutNewFieldsAndKeepsItsParameters() {
        // 历史计划 JSON 与旧配置都没有后两个字段
        String legacy=textOf(binding).replaceAll(",?\"(platform|jobParameters)\":null","");
        assertFalse(legacy.contains("platform")); assertFalse(legacy.contains("jobParameters"));
        assertEquals(binding,json.readValue(legacy,Binding.class)); assertFalse(binding.kubernetes());
        assertEquals(binding,json.readValue(textOf(binding),Binding.class));
        var plan=new Plan(binding,List.of(new Source(277L,"需求277","feature/req-277",sha)),"feature/req-277",null,null,sha);
        assertEquals(Map.of("deploy_test_env","test-scs-server","project_branch","feature/req-277","thctay_public_branch","master"),
                IntakeTestDeployment.parameters(plan));
        String k8sJson=textOf(k8s);
        assertEquals(k8s,json.readValue(k8sJson,Binding.class)); assertTrue(json.readValue(k8sJson,Binding.class).kubernetes());
    }
    String textOf(Binding value) { return json.writeValueAsString(value); }

    @Test void legacyJobWithOtherParameterNamesSubmitsThroughTheDeclaredMapping() {
        Binding renamed = new Binding("vm","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),
                "test-scs-saps","TEST","test-scs-server","10.10.116.43","master",true,
                IntakeTestDeployment.PLATFORM_VM,new JobParameters(null,"deploy_vm_env",Map.of("lease_public_branch","master"),Map.of()));
        when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(renamed)));
        when(jenkins.testJobDefinition(any())).thenReturn(json.readTree("""
            {"fullName":"test-scs-saps","buildable":true,"property":[{"parameterDefinitions":[
             {"name":"deploy_vm_env","choices":["test-scs-server"]},
             {"name":"project_branch"},{"name":"lease_public_branch"}]}]}
            """));
        service.submit(277L,new Request("vm",List.of(277L),null),"tester"); service.watch();
        verify(jenkins).submit(any(),eq(Map.of("project_branch","feature/req-277",
                "deploy_vm_env","test-scs-server","lease_public_branch","master")));
        // 旧环境任务的环境参数可以有多台非生产主机，但混有生产目标时整个 Job 不用于提测，哪怕参数名改过
        when(jenkins.testJobDefinition(any())).thenReturn(json.readTree("""
            {"fullName":"test-scs-saps","buildable":true,"property":[{"parameterDefinitions":[
             {"name":"deploy_vm_env","choices":["test-scs-server","prod-scs-server"]},
             {"name":"project_branch"},{"name":"lease_public_branch"}]}]}
            """));
        assertThrows(IllegalArgumentException.class,()->service.submit(277L,new Request("vm",List.of(277L),null),"tester"));
        verify(jenkins,times(1)).submit(any(),any());
    }

    /** 智能柜、叉车的旧环境任务是一个 Job 用环境参数区分 SIT/DEV/测试主机（选项是 IP），目标不再是唯一选项。 */
    @Test void legacyJobWithSeveralNonProductionHostsSubmitsOnlyTheRegisteredHost() {
        Binding legacy = new Binding("ol-order-vm","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),
                "test-scs-saps","TEST","10.10.116.53","10.10.116.53","master",true,
                IntakeTestDeployment.PLATFORM_VM,new JobParameters("project_branch","deploy_test_env",Map.of("thctay_public_branch","master"),Map.of()));
        when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(legacy)));
        when(jenkins.testJobDefinition(any())).thenReturn(json.readTree("""
            {"fullName":"test-scs-saps","buildable":true,"property":[{"parameterDefinitions":[
             {"name":"deploy_test_env","choices":["10.10.116.51","10.10.116.52","10.10.116.53"]},
             {"name":"project_branch"},{"name":"thctay_public_branch"}]}]}
            """));
        service.submit(277L,new Request("ol-order-vm",List.of(277L),null),"tester"); service.watch();
        verify(jenkins,times(1)).submit(any(),eq(Map.of("project_branch","feature/req-277",
                "deploy_test_env","10.10.116.53","thctay_public_branch","master")));
        // 登记的主机不在 Job 的选项里：不提交
        rows.clear();
        when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(
                new Binding("ol-order-vm","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),
                        "test-scs-saps","TEST","10.10.116.99","10.10.116.99","master",true,legacy.platform(),legacy.jobParameters()))));
        assertThrows(IllegalArgumentException.class,()->service.submit(277L,new Request("ol-order-vm",List.of(277L),null),"tester"));
        verify(jenkins,times(1)).submit(any(),any());
    }

    /** 叉车只有 SIT：共享的容器任务叫 test-k8s-*，登记的目标是本环境的命名空间。 */
    @Test void sitKubernetesBindingAcceptsTheSharedTestJobButOnlyItsOwnNamespace() {
        Binding sit = new Binding("k8s-sit","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),
                "test-k8s-scs-saps","SIT","sit-scs","","master",true,k8s.platform(),k8s.jobParameters());
        k8sJob(sit,k8sParameters);
        service.submit(277L,new Request("k8s-sit",List.of(277L),null),"tester"); service.watch();
        verify(jenkins,times(1)).submit(any(),eq(Map.of("BRANCH","feature/req-277","NAMESPACE","sit-scs",
                "SCS_PUBLIC_BRANCH","master","CHECK_ONLY","false","FORCE_DEPLOY","false")));

        // 命名空间必须带本环境的前缀：TEST 绑定不能登记 SIT 的命名空间
        IntakeTestDeploymentService.validateBinding(k8s);
        for (Binding bad : List.of(
                new Binding("k8s-sit","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),
                        "test-k8s-scs-saps","TEST","sit-scs","","master",true,k8s.platform(),k8s.jobParameters()),
                new Binding("k8s-sit","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),
                        "prod-k8s-scs-saps","TEST","test-scs","","master",true,k8s.platform(),k8s.jobParameters()))) {
            assertThrows(IllegalArgumentException.class,()->IntakeTestDeploymentService.validateBinding(bad));
        }
        // 选项里混有生产命名空间时整个 Job 不用于提测
        k8sJob(k8s,k8sParameters.replace("\"dev-scs\"","\"dev-scs\",\"prod-scs\""));
        assertThrows(IllegalArgumentException.class,()->service.submit(277L,new Request("k8s",List.of(277L),null),"tester"));
        verify(jenkins,times(1)).submit(any(),any());
    }

    /** 真实 MyBatis/H2 校验资格、回执和状态。远端只用桩，禁止请求真实 Job。 */
    @Nested
    class TestInput {
        private SqlSession session;
        private IntakeTestDeploymentMapper db;
        private final AgentJenkinsClient.ReleaseInput ready = new AgentJenkinsClient.ReleaseInput(
                AgentJenkinsClient.InputStatus.READY, "Release");
        private final AgentJenkinsClient.ReleaseInput none = new AgentJenkinsClient.ReleaseInput(
                AgentJenkinsClient.InputStatus.NONE, null);

        @BeforeEach void prepare() throws Exception {
            session = DeploymentTestSchema.deploymentDatabase().openSession(true);
            try (var sql = session.getConnection().createStatement()) {
                sql.execute(DeploymentTestSchema.deploymentMigration());
                sql.execute(DeploymentTestSchema.inputMigration());
                String functions = IntakeTestDeploymentMapperTest.class.getName();
                sql.execute("CREATE ALIAS JSON_EXTRACT FOR '" + functions + ".extract'");
                sql.execute("CREATE ALIAS JSON_UNQUOTE FOR '" + functions + ".unquote'");
                sql.execute("""
                        CREATE TABLE pm_intake_submit_test_review(
                            intake_id BIGINT, zentao_test_task_no VARCHAR(30), jenkins_environment_code VARCHAR(10),
                            jenkins_build_number BIGINT, jenkins_build_url VARCHAR(300), jenkins_build_status VARCHAR(30),
                            updated_at DATETIME)
                        """);
                sql.execute("INSERT INTO pm_intake_submit_test_review(intake_id,zentao_test_task_no) VALUES(277,'123')");
            }
            db = session.getMapper(IntakeTestDeploymentMapper.class);
            service = new IntakeTestDeploymentService(db, intakes, analyses, lines, configs, policies, jenkins, gitlab, json);
            intakes.findById(277L).setActualEffort("8h");
            running(45L, 124L);
        }

        private void running(long queue, long build) {
            when(jenkins.submit(any(), any())).thenReturn(queue);
            when(jenkins.queue(any(), eq(queue), any())).thenReturn(new AgentJenkinsClient.QueueState("STARTED",queue,build,true));
            when(jenkins.build(any(), eq(build), any())).thenReturn(new AgentJenkinsClient.BuildState("RUNNING",build,null,true,queue));
            when(jenkins.pendingReleaseInput(any(), eq(build))).thenReturn(ready);
            when(jenkins.matchesRunningTestBuild(any(), eq(build), eq(queue), any())).thenReturn(true);
            when(jenkins.confirmTestRelease(any(), eq(build), eq("Release"))).thenReturn(AgentJenkinsClient.InputReceipt.ACCEPTED);
        }

        @AfterEach void close() {
            if (session != null) session.close();
        }

        private View submit(Request request) {
            var view = service.submit(277L, request, "tester");
            service.watch();
            assertEquals("QUEUED", db.find(view.id()).status());
            return view;
        }

        @Test void delayedReviewCannotOverwriteAnotherAttemptAndMainEnvironmentIsPreserved() throws Exception {
            try (var sql = session.getConnection().createStatement()) {
                sql.execute("UPDATE pm_intake_submit_test_review SET jenkins_environment_code='SIT'");
            }
            var first = submit(single());
            when(jenkins.build(any(),eq(124L),any())).thenReturn(new AgentJenkinsClient.BuildState("FINISHED",124,"FAILURE",true,45L));
            service.watch();
            var old = db.find(first.id());
            assertEquals("FAILED",old.status());
            service.submit(277L,new Request("test",List.of(),first.id()),"dev");
            assertEquals(0,db.updateReview(old,"TEST"));
            try (var sql = session.getConnection().createStatement();
                 var record = sql.executeQuery("SELECT * FROM pm_intake_submit_test_review WHERE intake_id=277")) {
                assertTrue(record.next());
                assertEquals("SIT",record.getString("jenkins_environment_code"));
                assertEquals("PENDING",record.getString("jenkins_build_status"));
                assertNull(record.getString("jenkins_build_url"));
            }
            service.submitForReview(277L,List.of(),"tester");
            assertEquals(0,db.updateReview(old,"TEST"));
        }

        @Test void sharedPublicWaitsForTheFirstTerminalResultAndCooldownThenContinuesAfterFailure() throws Exception {
            configureMiddle(null);
            var batch = service.submitForReview(277L,List.of(single(),middleRequest()),"dev");
            var first = batch.getFirst();
            var second = batch.getLast();
            assertEquals(2, batch.size());
            var registered = service.board(277L);
            assertEquals(registered.cycleId(),registered.systems().getLast().item().batchId());
            assertEquals("等待同组任务结束",registered.systems().getLast().reason());
            assertEquals("SIT",second.plan().binding().environmentCode());
            assertEquals("TEST",first.plan().binding().environmentCode());
            service.watch();
            assertEquals("QUEUED",db.find(first.id()).status());
            assertEquals("PENDING",db.find(second.id()).status());
            when(jenkins.build(any(),eq(124L),any())).thenReturn(new AgentJenkinsClient.BuildState("FINISHED",124,"FAILURE",true,45L));
            service.watch();
            service.watch();
            assertEquals("FAILED",db.find(first.id()).status());
            assertTrue(db.waitingReason(second.id()).contains("间隔"));
            verify(jenkins,times(1)).submit(any(),any());
            try (var sql = session.getConnection().createStatement()) {
                sql.execute("UPDATE pm_intake_test_deployment SET updated_at=TIMESTAMPADD(SECOND,-12,CURRENT_TIMESTAMP) WHERE status='FAILED'");
            }
            session.clearCache();
            service.watch();
            assertEquals("QUEUED",db.find(second.id()).status());
            verify(jenkins).submit(any(),eq(Map.of("BRANCH","fix/payment","NAMESPACE","sit-pay",
                    "PAY_PUBLIC","feature/shared","FORCE_DEPLOY","false","CHECK_ONLY","false")));
            assertEquals("FAILED",service.board(277L).status());
        }

        @Test void longRunningJobsCannotStarveIndependentWorkBeyondTheFirstThirty() throws Exception {
            var next = service.submit(277L,single(),"tester");
            String plan = db.find(next.id()).planJson();
            for (int i=0; i<31; i++) {
                String id = "earlier-" + i;
                db.insert(new Row(id,277L,"running:"+i,plan,"PENDING",null,null,null,null,null,"dev",null,null));
            }
            try (var sql = session.getConnection().createStatement()) {
                sql.execute("""
                        UPDATE pm_intake_test_deployment SET status='RUNNING',queue_id=45,build_number=124,
                        created_at='2020-01-01',message='正在构建并发布测试环境' WHERE id LIKE 'earlier-%'
                        """);
            }
            service.watch();
            assertEquals("QUEUED", db.find(next.id()).status());
            verify(jenkins, times(31)).build(any(),eq(124L),any());
            verify(jenkins, times(1)).submit(any(),any());
        }

        @Test void interruptedPreparationKeepsItsPublicResourceAndBlocksFollowingWork() throws Exception {
            configureMiddle(null);
            var batch = service.submitBatch(277L,List.of(single(),middleRequest()),"dev");
            db.claim(batch.getFirst().id());
            try (var sql = session.getConnection().createStatement()) {
                sql.execute("""
                        UPDATE pm_intake_test_deployment SET updated_at=TIMESTAMPADD(MINUTE,-11,CURRENT_TIMESTAMP)
                        WHERE status='PREPARING'
                        """);
            }
            service.watch();
            assertEquals("UNKNOWN",db.find(batch.getFirst().id()).status());
            assertEquals("PENDING",db.find(batch.getLast().id()).status());
            assertEquals("同组任务结果待核实",db.waitingReason(batch.getLast().id()));
            verify(jenkins,never()).submit(any(),any());
        }

        @Test void unavailableHealthAndLaterDeploymentsDoNotProduceAFalseReadyState() {
            configureMiddle("payments");
            var release = submit(middleRequest());
            when(jenkins.build(any(),eq(124L),any())).thenReturn(new AgentJenkinsClient.BuildState("FINISHED",124,"SUCCESS",true,45L));
            when(jenkins.repositoryRevision(any(),eq(124L),eq("payments/pay"))).thenReturn(merged);
            when(jenkins.healthStageSucceeded(any(),eq(124L),any())).thenThrow(mock(AgentJenkinsClient.ClientFailure.class));
            service.watch();
            assertEquals("HEALTH",service.board(277L).status());
            assertEquals("READY",service.confirmHealth(277L,release.id(),new HealthRequest("服务检查通过"),"tester").status());
            db.insert(new Row("other",278L,"jenkins:test-pay",db.find(release.id()).planJson(),"PENDING",
                    null,null,null,null,null,"other",null,null));
            var board = service.board(277L);
            assertEquals("FAILED",board.status());
            assertEquals("SUPERSEDED",board.systems().getFirst().status());
        }

        @Test void unknownSubmissionHoldsTheWholeSharedGroup() {
            configureMiddle(null);
            var batch = service.submitBatch(277L,List.of(single(),middleRequest()),"dev");
            when(jenkins.submit(any(),any())).thenThrow(new IllegalStateException("timeout"));
            service.watch();
            service.watch();
            assertEquals("UNKNOWN",service.board(277L).status());
            assertEquals("同组任务结果待核实",db.waitingReason(batch.getLast().id()));
            assertEquals("PENDING",db.find(batch.getLast().id()).status());
            verify(jenkins,times(1)).submit(any(),any());
        }

        @Test void independentGroupsRequireBothHealthChecksAndSupplementOnlyReplacesOneSystem() {
            configureMiddle("payments");
            var batch = service.submitForReview(277L,List.of(single(),middleRequest()),"dev");
            var first = batch.getFirst();
            var second = batch.getLast();
            String cycle = service.board(277L).cycleId();
            assertThrows(IllegalArgumentException.class, () -> service.confirmHealth(277L, first.id(),new HealthRequest("提前"),"tester"));
            service.watch();
            assertEquals("QUEUED",db.find(first.id()).status());
            assertEquals("QUEUED",db.find(second.id()).status());
            when(jenkins.build(any(),eq(124L),any())).thenReturn(new AgentJenkinsClient.BuildState("FINISHED",124,"SUCCESS",true,45L));
            when(jenkins.repositoryRevision(any(),eq(124L),eq(binding.projectPath()))).thenReturn(sha);
            when(jenkins.repositoryRevision(any(),eq(124L),eq("payments/pay"))).thenReturn(merged);
            when(jenkins.healthStageSucceeded(any(),eq(124L),eq("应用健康检查"))).thenReturn(true);
            service.watch();
            var check = service.board(277L);
            assertEquals("HEALTH",check.status());
            assertEquals(1,check.readyCount());
            assertEquals("JENKINS",check.systems().getLast().item().healthStatus());
            assertThrows(IllegalArgumentException.class, () -> service.confirmHealth(277L, first.id(),new HealthRequest(" "),"tester"));
            var readyBoard = service.confirmHealth(277L,first.id(),new HealthRequest("已核对测试主机服务健康"),"tester");
            assertEquals("READY",readyBoard.status());
            assertEquals(2,readyBoard.readyCount());
            assertEquals("tester",readyBoard.systems().getFirst().item().healthBy());
            assertThrows(IllegalArgumentException.class, () -> service.confirmHealth(277L, first.id(),new HealthRequest("覆盖"),"other"));
            var repair = service.submit(277L,new Request("mid-sit",List.of(),second.id()),"dev");
            var latest = service.board(277L);
            assertEquals(cycle,latest.cycleId());
            assertEquals("RUNNING", latest.status());
            assertEquals(1,latest.readyCount());
            assertEquals(2,latest.systems().size());
            assertEquals(first.id(),latest.systems().getFirst().deployment().id());
            assertEquals(repair.id(),latest.systems().getLast().deployment().id());
            assertEquals("fix/payment",repair.plan().branch());
            assertEquals("feature/shared",IntakeTestDeployment.parameters(repair.plan()).get("PAY_PUBLIC"));
            assertThrows(IllegalArgumentException.class, () -> service.confirmHealth(277L,second.id(),new HealthRequest("核验旧版"),"tester"));
            assertEquals("8h",intakes.findById(277L).getActualEffort());
            assertEquals(3,service.history(277L).size());
            assertEquals(cycle, service.history(277L).getFirst().item().cycleId());
            assertEquals("tester", service.history(277L).getLast().item().healthBy());
            assertTrue(service.history(277L, 2).isEmpty());
            assertThrows(IllegalArgumentException.class, () -> service.history(277L, 0));
            service.submitForReview(277L,List.of(),"dev");
            assertEquals("EMPTY",service.board(277L).status());
            assertNotEquals(cycle,service.board(277L).cycleId());
        }

        @Test void loopbackPublishesAndConfirmsExactlyOnceThroughTheRealClientAndDatabase() throws Exception {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/ci/";
            var local = new Binding(binding.id(), binding.businessLineCode(), binding.systemName(), binding.projectPath(),
                    binding.instanceId(), baseUrl, binding.jobName(), "TEST", binding.deployTarget(), "localhost", "master", true);
            when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(local)));
            when(policies.current()).thenReturn(new AgentJenkinsPolicy.Policy(List.of(new AgentJenkinsPolicy.Instance(
                    "jenkins","Jenkins",baseUrl,"tester","jenkins.credentials","token",true)),List.of()));
            String job = "/ci/job/test-scs-saps/";
            String jobUrl = baseUrl + "job/test-scs-saps/";
            String proceed = job + "124/input/Release/proceedEmpty";
            var posts = new CopyOnWriteArrayList<String>();
            var actions = List.of(Map.of("parameters", List.of(
                    Map.of("name","project_branch","value","feature/req-277"),
                    Map.of("name","deploy_test_env","value","test-scs-server"),
                    Map.of("name","thctay_public_branch","value","master"))),
                    Map.of("remoteUrls",List.of("https://git.invalid/scs/scs-saps.git"),"lastBuiltRevision",Map.of("SHA1",sha)));
            var jobDefinition = jenkins.testJobDefinition(null);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                exchange.getRequestBody().readAllBytes();
                boolean post = "POST".equals(exchange.getRequestMethod());
                if (post) posts.add(path);
                Object data = null;
                int status = 200;
                if (post && path.equals(job + "buildWithParameters")) {
                    exchange.getResponseHeaders().set("Location", "/ci/queue/item/45/");
                    status = 201;
                } else if (post && path.equals(proceed)) {
                    status = 200;
                } else if (path.equals(job + "api/json")) {
                    data = jobDefinition;
                } else if (path.equals("/ci/queue/item/45/api/json")) {
                    data = Map.of("id",45,"actions",actions,"task",Map.of("url",jobUrl),
                            "executable",Map.of("number",124,"url",jobUrl+"124/"));
                } else if (path.equals(job + "124/api/json")) {
                    var build = new HashMap<String,Object>(Map.of("number",124,"url",jobUrl+"124/","queueId",45,
                            "actions",actions,"building",!posts.contains(proceed)));
                    if (posts.contains(proceed)) build.put("result","SUCCESS");
                    data = build;
                } else if (path.equals(job + "124/wfapi/pendingInputActions")) {
                    data = List.of(Map.of("id","Release","message","是否发布？","inputs", List.of(),
                            "proceedUrl",job+"124/wfapi/inputSubmit?inputId=Release"));
                } else status = 404;
                try (exchange) {
                    byte[] bytes = data == null ? new byte[0] : json.writeValueAsBytes(data);
                    exchange.sendResponseHeaders(status, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            var client = new AgentJenkinsClient(json);
            server.start();
            try {
                service = new IntakeTestDeploymentService(db,intakes,analyses,lines,configs,policies,client,gitlab,json);
                var release = submit(single());
                service.watch();
                assertEquals("ACCEPTED", db.inputConfirmation(release.id()).state());
                assertEquals("RUNNING", db.find(release.id()).status());
                service.watch();
                service.watch();
                Row finished = db.find(release.id());
                assertEquals("SUCCESS", finished.status());
                assertEquals(sha, finished.actualSha());
                assertTrue(finished.message().contains("已自动确认"));
                assertEquals(List.of(job + "buildWithParameters", proceed), posts);
            } finally {
                client.close();
                server.stop(0);
            }
        }

        @Test void confirmsNewTestBuildOnceThenChecksRevisionAndRearmsOnlyForExplicitRepublish() throws Exception {
            var first = submit(single());
            assertEquals("ARMED", db.inputConfirmation(first.id()).state());
            when(jenkins.pendingReleaseInput(any(), eq(124L))).thenReturn(none, ready, ready, none);
            service.watch();
            verify(jenkins, never()).confirmTestRelease(any(), anyLong(), any());
            service.watch();
            assertEquals("ACCEPTED", db.inputConfirmation(first.id()).state());
            assertTrue(db.find(first.id()).message().contains("已自动确认"));
            assertEquals("RUNNING", db.find(first.id()).status());
            service.watch();
            service.watch();
            assertEquals("CONTINUED", db.inputConfirmation(first.id()).state());
            verify(jenkins).confirmTestRelease(any(), eq(124L), eq("Release"));
            verify(jenkins).matchesRunningTestBuild(any(), eq(124L), eq(45L), eq(IntakeTestDeployment.parameters(first.plan())));
            when(jenkins.build(any(),eq(124L),any())).thenReturn(new AgentJenkinsClient.BuildState("FINISHED",124,"SUCCESS",true,45L));
            when(jenkins.repositoryRevision(any(),eq(124L),any())).thenReturn(base);
            service.watch();
            assertEquals("VERSION_MISMATCH", db.find(first.id()).status());
            running(46L, 125L);
            var next = service.submit(277L, new Request("test",List.of(277L),first.id()), "tester");
            service.watch();
            assertEquals("PENDING", db.find(next.id()).status());
            assertTrue(db.waitingReason(next.id()).contains("间隔"));
            verify(jenkins, times(1)).submit(any(), any());
            try (var sql = session.getConnection().createStatement()) {
                sql.execute("UPDATE pm_intake_test_deployment SET updated_at=TIMESTAMPADD(SECOND,-11,CURRENT_TIMESTAMP) WHERE status='VERSION_MISMATCH'");
            }
            session.clearCache();
            service.watch();
            assertEquals("QUEUED", db.find(next.id()).status());
            service.watch();
            assertEquals("ACCEPTED", db.inputConfirmation(next.id()).state());
            verify(jenkins).confirmTestRelease(any(), eq(125L), eq("Release"));
            verify(jenkins, times(2)).submit(any(), any());
            assertEquals("8h", intakes.findById(277L).getActualEffort());
        }

        @Test void checksSitNamespaceAndKeepsReceiptWithoutChangingZentao() throws Exception {
            Binding sit = new Binding("sit","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),
                    "test-k8s-scs-saps","SIT","sit-scs","","master",true,k8s.platform(),k8s.jobParameters());
            k8sJob(sit,k8sParameters);
            var release = submit(new Request("sit",List.of(),null));
            service.watch();
            verify(jenkins).matchesRunningTestBuild(any(), eq(124L), eq(45L), eq(Map.of("BRANCH","feature/req-277",
                    "NAMESPACE","sit-scs","SCS_PUBLIC_BRANCH","master","CHECK_ONLY","false","FORCE_DEPLOY","false")));
            verify(jenkins).confirmTestRelease(any(), eq(124L), eq("Release"));
            when(jenkins.build(any(),eq(124L),any())).thenReturn(new AgentJenkinsClient.BuildState("FINISHED",124,"SUCCESS",true,45L));
            when(jenkins.repositoryRevision(any(),eq(124L),any())).thenReturn(sha);
            service.watch();
            assertEquals("SUCCESS", db.find(release.id()).status());
            try (var sql = session.getConnection().createStatement();
                 var result = sql.executeQuery("SELECT * FROM pm_intake_submit_test_review WHERE intake_id=277")) {
                assertTrue(result.next());
                assertEquals("SIT", result.getString("jenkins_environment_code"));
                assertEquals("123", result.getString("zentao_test_task_no"));
                assertEquals("SUCCESS", result.getString("jenkins_build_status"));
            }
        }

        @Test void checksTheMergedBranchInsteadOfPublishingOneSource() {
            var release = service.submit(277L, new Request("test",List.of(278L),null), "tester");
            String branch = release.plan().branch();
            when(gitlab.branch(repo, branch)).thenReturn(null, new AgentGitLabClient.Branch(branch, merged, false, false));
            service.watch();
            service.watch();
            assertEquals("ACCEPTED", db.inputConfirmation(release.id()).state());
            verify(jenkins).confirmTestRelease(any(), eq(124L), eq("Release"));
            verify(jenkins).matchesRunningTestBuild(any(), eq(124L), eq(45L), argThat(p -> branch.equals(p.get("project_branch"))));
        }

        @Test void lostResponseAndRestartCannotSendAgainAndFailureIsStillObserved() {
            var release = submit(single());
            when(jenkins.confirmTestRelease(any(), eq(124L), eq("Release")))
                    .thenThrow(mock(AgentJenkinsClient.ClientFailure.class));
            service.watch();
            assertEquals("UNCERTAIN", db.inputConfirmation(release.id()).state());
            assertTrue(db.find(release.id()).message().contains("待核实"));
            service = new IntakeTestDeploymentService(db, intakes, analyses, lines, configs, policies, jenkins, gitlab, json);
            service.watch();
            when(jenkins.pendingReleaseInput(any(), anyLong())).thenReturn(none);
            service.watch();
            when(jenkins.build(any(),eq(124L),any())).thenReturn(new AgentJenkinsClient.BuildState("FINISHED",124,"FAILURE",true,45L));
            service.watch();
            assertEquals("FAILED", db.find(release.id()).status());
            assertEquals("UNCERTAIN", db.inputConfirmation(release.id()).reasonCode());
            verify(jenkins).confirmTestRelease(any(), eq(124L), eq("Release"));
            verify(jenkins).submit(any(), any());
        }

        @Test void temporaryReadFailureCanRecoverButRejectedApprovalIsNotRetried() {
            var release = submit(single());
            when(jenkins.pendingReleaseInput(any(), eq(124L)))
                    .thenThrow(mock(AgentJenkinsClient.ClientFailure.class)).thenReturn(ready, ready, none);
            when(jenkins.confirmTestRelease(any(), eq(124L), eq("Release")))
                    .thenReturn(AgentJenkinsClient.InputReceipt.REJECTED);
            service.watch();
            assertTrue(db.find(release.id()).message().contains("稍后重查"));
            assertEquals("ARMED", db.inputConfirmation(release.id()).state());
            service.watch();
            service.watch();
            assertTrue(db.find(release.id()).message().contains("核对权限"));
            assertEquals("MANUAL", db.inputConfirmation(release.id()).state());
            service.watch();
            assertEquals("CONTINUED", db.inputConfirmation(release.id()).state());
            assertFalse(db.find(release.id()).message().contains("已自动确认"));
            verify(jenkins).confirmTestRelease(any(), eq(124L), eq("Release"));
            verify(jenkins).submit(any(), any());
        }

        @Test void anotherNodeEvenWithTheSameMessageRemainsManual() {
            var release = submit(single());
            when(jenkins.pendingReleaseInput(any(), eq(124L))).thenReturn(ready, none,
                    new AgentJenkinsClient.ReleaseInput(AgentJenkinsClient.InputStatus.READY,"Other"));
            service.watch();
            service.watch();
            service.watch();
            assertTrue(db.find(release.id()).message().contains("人工处理"));
            verify(jenkins).confirmTestRelease(any(), anyLong(), anyString());
        }

        @Test void ordinaryRunningBuildAndInterruptedClaimNeverPost() {
            when(jenkins.pendingReleaseInput(any(),eq(124L))).thenReturn(none);
            var release = submit(single());
            service.watch();
            service.watch();
            assertEquals("ARMED", db.inputConfirmation(release.id()).state());
            assertEquals(1, db.decideInput(db.find(release.id()), "Release", "SENDING", "CLAIMED"));
            when(jenkins.pendingReleaseInput(any(),eq(124L))).thenReturn(ready);
            service.watch();
            assertTrue(db.find(release.id()).message().contains("待核实"));
            verify(jenkins, never()).confirmTestRelease(any(), anyLong(), any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"DEV","OLD","BRANCH","BUILD","MANUAL","UNAVAILABLE","QUEUE","BINDING","CANCELLED"})
        void doesNotConfirmWhenTheTargetOrActionIsNotVerified(String reason) throws Exception {
            if ("DEV".equals(reason)) {
                var dev = new Binding("test","BL000011","scs-saps","scs/scs-saps","jenkins",binding.baseUrl(),
                        "test-scs-saps","DEV","test-scs-server","host","master",true);
                when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn(json.writeValueAsString(List.of(dev)));
            }
            var release = submit(single());
            switch (reason) {
                case "DEV" -> assertNull(db.inputConfirmation(release.id()));
                case "OLD" -> {
                    try (var sql = session.getConnection().createStatement()) {
                        sql.executeUpdate("DELETE FROM pm_intake_test_input_confirmation");
                    }
                }
                case "BRANCH" -> when(gitlab.branch(repo,release.plan().branch())).thenReturn(
                        new AgentGitLabClient.Branch(release.plan().branch(),base,false,false));
                case "BUILD" -> when(jenkins.matchesRunningTestBuild(any(), anyLong(), anyLong(), any())).thenReturn(false);
                case "MANUAL","UNAVAILABLE" -> when(jenkins.pendingReleaseInput(any(),anyLong())).thenReturn(
                        new AgentJenkinsClient.ReleaseInput(AgentJenkinsClient.InputStatus.valueOf(reason),null));
                case "QUEUE" -> when(jenkins.build(any(),eq(124L),any())).thenReturn(
                        new AgentJenkinsClient.BuildState("RUNNING",124,null,true,999L));
                case "BINDING" -> when(configs.findPlainValue("intake.testDeploy","bindings")).thenReturn("[]");
                case "CANCELLED" -> intakes.findById(277L).setDemandStatus("已终止");
                default -> fail(reason);
            }
            service.watch();
            service.watch();
            verify(jenkins, never()).confirmTestRelease(any(),anyLong(),any());
            if (Set.of("DEV","OLD","QUEUE","BINDING").contains(reason))
                verify(jenkins, never()).pendingReleaseInput(any(), anyLong());
            else assertEquals("MANUAL", db.inputConfirmation(release.id()).state());
            assertNotNull(db.find(release.id()).activeKey());
        }
    }
}
