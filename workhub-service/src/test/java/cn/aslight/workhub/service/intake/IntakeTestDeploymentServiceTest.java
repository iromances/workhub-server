package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.*;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.intake.*;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.*;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.agent.*;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.*;
import org.springframework.dao.DuplicateKeyException;
import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.*;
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
}
