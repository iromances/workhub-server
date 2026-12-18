package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.IntakeTestDeploymentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.Binding;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.Plan;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.Row;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.Source;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.agent.AgentJenkinsClient;
import cn.aslight.workhub.service.agent.AgentJenkinsPolicy;
import cn.aslight.workhub.service.intake.GitlabRepositoryService;
import cn.aslight.workhub.service.intake.GitlabRepositoryService.GitlabProjectSystem;
import cn.aslight.workhub.service.mcp.RepositoryBranchResolver.Selection;
import cn.aslight.workhub.service.system.GitlabSettingsService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RepositoryBranchResolverTest {
    private static final String LINE = "BL000101";
    private static final String PROJECT = "group/service";
    private static final String SHA = "a".repeat(40);
    private static final String URL = "https://jenkins.example.test/";
    private static final String FEATURE = "feature/issue";
    private static final String MERGED = "test/workhub-" + "f".repeat(32);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 18, 12, 0);

    private final ObjectMapper json = new ObjectMapper();
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final BusinessLineMapper lines = mock(BusinessLineMapper.class);
    private final IntakeTestDeploymentMapper deployments = mock(IntakeTestDeploymentMapper.class);
    private final SysConfigService configs = mock(SysConfigService.class);
    private final AgentJenkinsPolicy policies = mock(AgentJenkinsPolicy.class);
    private final AgentJenkinsClient jenkins = mock(AgentJenkinsClient.class);
    private final GitlabRepositoryService repositories = mock(GitlabRepositoryService.class);
    private final RepositoryBranchResolver resolver = new RepositoryBranchResolver(
            new GitlabSettingsService(configs), repositories, intakes, lines, deployments, configs, policies, jenkins, json);
    private final IntakeRecordEntity intake = new IntakeRecordEntity();
    private final Binding target = binding("one", PROJECT, "test-east", true);
    private final AgentJenkinsClient.Target endpoint = new AgentJenkinsClient.Target(
            URI.create(URL), List.of("test-one"), "bot", "secret-placeholder");

    @BeforeEach
    void setup() {
        var line = new BusinessLineEntity();
        line.setGitlabGroupName("group");
        when(lines.findByCode(LINE)).thenReturn(line);
        intake.setBusinessLineCode(LINE);
        intake.setDevelopmentBranchName(FEATURE);
        intake.setLatestDevelopmentDraftJson("{\"workItems\":[{\"systemTags\":[\"service\"]}]}");
        when(intakes.findById(42L)).thenReturn(intake);
    }

    @Test
    void productionUsesConfiguredDefaultWithoutLookingUpTestReleases() {
        assertEquals(new Selection("master", "PRODUCTION_DEFAULT", null),
                resolver.resolve(LINE, "PROD", true, PROJECT, 42L, null));
        when(configs.findPlainValue("gitlab.global", "productionBranch")).thenReturn("main");
        assertEquals("main", resolver.resolve(LINE, "PRODUCTION", true, PROJECT, null, null).branch());
        verifyNoInteractions(deployments, intakes, jenkins);
    }

    @Test
    void developmentBranchDoesNotDependOnTestReleaseOrJenkins() {
        assertEquals(new Selection(FEATURE, "REQUIREMENT", null), resolve(42L, null));
        verifyNoInteractions(repositories);
        prepareDeployment(MERGED);
        assertEquals(new Selection(FEATURE, "REQUIREMENT", SHA), resolve(42L, "one"));
        when(jenkins.jobDetail(endpoint)).thenThrow(new IllegalStateException("secret-placeholder"));
        assertEquals(new Selection(FEATURE, "REQUIREMENT", null), resolve(42L, null));
        var error = assertThrows(IllegalArgumentException.class, () -> resolve(null, null));
        assertFalse(error.getMessage().contains("secret-placeholder"));
    }

    @Test
    void missingOrUnrelatedRequirementNeverFallsBackToValidDeployment() {
        bind(target);
        assertThrows(IllegalArgumentException.class, () -> resolve(99L, null));
        intake.setBusinessLineCode("BL000999");
        assertThrows(IllegalArgumentException.class, () -> resolve(42L, null));
        intake.setBusinessLineCode(LINE);
        intake.setDevelopmentBranchName(" ");
        assertThrows(IllegalArgumentException.class, () -> resolve(42L, null));
        intake.setDevelopmentBranchName(FEATURE);
        for (String draft : List.of("{}", "{", "{\"workItems\":[{\"systemTags\":[\"service-extra\"]}]}",
                "{\"businessLineCode\":\"BL000999\",\"workItems\":[{\"systemTags\":[\"service\"]}]}")) {
            intake.setLatestDevelopmentDraftJson(draft);
            assertThrows(IllegalArgumentException.class, () -> resolve(42L, null));
        }
        verifyNoInteractions(deployments, jenkins);
    }

    @Test
    void subgroupRequiresExactPathOrBoundSystem() {
        lines.findByCode(LINE).setGitlabGroupName("GROUP/");
        String nested = "group/mobile/service";
        assertThrows(IllegalArgumentException.class, () -> resolver.resolve(LINE, "TEST", false, nested, 42L, null));
        bind(binding("two", nested, "test-mobile", true));
        assertEquals(FEATURE, resolver.resolve(LINE, "TEST", false, nested, 42L, null).branch());
        bind();
        intake.setLatestDevelopmentDraftJson("{\"workItems\":[{\"systemTags\":[\"mobile/service\"]}]}");
        assertEquals(FEATURE, resolver.resolve(LINE, "TEST", false, nested, 42L, null).branch());
        verify(repositories).listGroupProjectSystems(LINE);
    }

    @Test
    void uniqueGitlabDisplayNameCanResolveAnUnboundSystemButCannotCrossProjects() {
        intake.setLatestDevelopmentDraftJson("{\"workItems\":[{\"systemTags\":[\"Billing Backend\"]}]}");
        var requested = new GitlabProjectSystem("Billing Backend", "service", PROJECT, null);
        var other = new GitlabProjectSystem("Billing Backend", "api", "group/billing/api", null);
        when(repositories.listGroupProjectSystems(LINE)).thenReturn(List.of(requested));
        assertEquals(FEATURE, resolve(42L, null).branch());
        when(repositories.listGroupProjectSystems(LINE)).thenReturn(List.of(requested, other));
        assertThrows(IllegalArgumentException.class, () -> resolve(42L, null));
        when(repositories.listGroupProjectSystems(LINE)).thenReturn(List.of(other));
        assertThrows(IllegalArgumentException.class, () -> resolve(42L, null));
        when(repositories.listGroupProjectSystems(LINE)).thenThrow(new IllegalStateException("secret-placeholder"));
        var failure = assertThrows(IllegalArgumentException.class, () -> resolve(42L, null));
        assertFalse(failure.getMessage().contains("secret-placeholder"));
    }

    @Test
    void refusesDisplayNameThatAlreadyIdentifiesAnotherProjectPath() {
        intake.setLatestDevelopmentDraftJson("{\"workItems\":[{\"systemTags\":[\"billing\"]}]}");
        when(repositories.listGroupProjectSystems(LINE)).thenReturn(List.of(
                new GitlabProjectSystem("billing", "service", PROJECT, null),
                new GitlabProjectSystem("other", "billing", "group/billing", null)));
        assertThrows(IllegalArgumentException.class, () -> resolve(42L, null));
    }

    @Test
    void selectsBusinessBranchForSingleAndMergedReleasesAndNeverUsesPublicDependency() {
        prepareDeployment(FEATURE);
        assertEquals(new Selection(FEATURE, "TEST_DEPLOYMENT", SHA), resolve(null, null));
        rows(row(target, MERGED, "SUCCESS", SHA, NOW));
        assertEquals(new Selection(MERGED, "TEST_DEPLOYMENT", SHA), resolve(null, null));
        verify(jenkins, times(2)).jobDetail(endpoint);
        verifyNoMoreInteractions(jenkins);
    }

    @Test
    void onlyEnabledExactTargetCanBeUsedAndAmbiguityNeedsAnExplicitBinding() {
        assertThrows(IllegalArgumentException.class, () -> resolve(null, null));
        bind(binding("one", PROJECT, "test-east", false), binding("two", "group/other", "test-west", true));
        assertThrows(IllegalArgumentException.class, () -> resolve(null, "one"));
        assertThrows(IllegalArgumentException.class, () -> resolve(null, "two"));
        prepareDeployment(FEATURE);
        bind(target, binding("other", PROJECT, "test-west", true));
        assertThrows(IllegalArgumentException.class, () -> resolve(null, null));
        assertThrows(IllegalArgumentException.class, () -> resolver.resolve(LINE, "SIT", false, PROJECT, null, "one"));
        assertThrows(IllegalArgumentException.class, () -> resolver.resolve("BL000999", "TEST", false, PROJECT, null, "one"));
        assertEquals(FEATURE, resolve(null, "one").branch());
    }

    @Test
    void neverSkipsUnknownFailedOverlappingOrConflictingNewerAttempt() {
        bind(target);
        Row old = row(target, FEATURE, "SUCCESS", SHA, NOW.minusHours(1));
        for (String status : List.of("UNKNOWN", "RUNNING", "FAILED", "PENDING", "VERSION_MISMATCH")) {
            rows(row(target, MERGED, status, SHA, NOW), old);
            assertThrows(IllegalArgumentException.class, () -> resolve(null, null));
        }
        for (Row invalid : List.of(row(target, MERGED, "SUCCESS", "b".repeat(40), NOW),
                row(target, MERGED, "SUCCESS", SHA, old.createdAt()),
                row(target, MERGED, "SUCCESS", SHA, old.createdAt().plusSeconds(10)),
                row(binding("replacement", PROJECT, "test-east", true), MERGED, "SUCCESS", SHA, NOW))) {
            rows(invalid, old);
            assertThrows(IllegalArgumentException.class, () -> resolve(null, null));
        }
        verifyNoInteractions(jenkins);
    }

    @Test
    void overlappingJobThatFinishedLastDoesNotHideAConflictingDeployment() {
        prepareDeployment(FEATURE);
        Row earlier = row(target, FEATURE, "SUCCESS", SHA, NOW.minusHours(1));
        Row later = row(target, MERGED, "SUCCESS", SHA, NOW);
        for (var finished : List.of(later.updatedAt(), later.updatedAt().plusMinutes(1))) {
            Row updated = new Row(earlier.id(), earlier.intakeId(), null, earlier.planJson(), earlier.status(),
                    earlier.queueId(), earlier.buildNumber(), null, SHA, null, "tester", earlier.createdAt(), finished);
            rows(updated, later);
            assertThrows(IllegalArgumentException.class, () -> resolve(null, null));
        }
        verifyNoInteractions(jenkins);
    }

    @Test
    void rejectsNewerJenkinsExecutionOrChangedInstanceWithoutForwardingCredentials() {
        prepareDeployment(FEATURE);
        for (String build : List.of("{\"number\":8,\"building\":false,\"result\":\"SUCCESS\"}",
                "{\"number\":7,\"building\":true}", "{\"number\":7,\"building\":false,\"result\":\"FAILURE\"}")) {
            when(jenkins.jobDetail(endpoint)).thenReturn(json.readTree("{\"fullName\":\"test-one\",\"lastBuild\":" + build + "}"));
            assertThrows(IllegalArgumentException.class, () -> resolve(null, null));
        }
        instance("https://changed.example.test/");
        assertThrows(IllegalArgumentException.class, () -> resolve(null, null));
        verify(jenkins, times(3)).jobDetail(endpoint);
        verifyNoMoreInteractions(jenkins);
    }

    private Selection resolve(Long intakeId, String bindingId) {
        return resolver.resolve(LINE, "TEST", false, PROJECT, intakeId, bindingId);
    }

    private Binding binding(String id, String project, String deployTarget, boolean enabled) {
        return new Binding(id, LINE, "service", project, "build", URL, "test-" + id, "TEST",
                deployTarget, "server", "master", enabled);
    }

    private void bind(Binding... bindings) {
        when(configs.findPlainValue("intake.testDeploy", "bindings")).thenReturn(json.writeValueAsString(bindings));
    }

    private void prepareDeployment(String branch) {
        bind(target);
        rows(row(target, branch, "SUCCESS", SHA, NOW));
        instance(URL);
        when(configs.requireSecretValue("credentials", "token")).thenReturn("secret-placeholder");
        when(jenkins.jobDetail(endpoint)).thenReturn(json.readTree("""
                {"fullName":"test-one","lastBuild":{"number":7,"building":false,"result":"SUCCESS"}}
                """));
    }

    private void instance(String url) {
        var instance = new AgentJenkinsPolicy.Instance("build", "build", url, "bot", "credentials", "token", true);
        when(policies.current()).thenReturn(new AgentJenkinsPolicy.Policy(List.of(instance), List.of()));
    }

    private Row row(Binding binding, String branch, String status, String actual, LocalDateTime created) {
        var source = new Source(42L, "example", FEATURE, SHA);
        var sources = branch.equals(MERGED) ? List.of(source, new Source(45L, "other", "feature/other", SHA)) : List.of(source);
        var plan = new Plan(binding, sources, branch, null, null, SHA);
        return new Row("deployment", 42L, null, json.writeValueAsString(plan), status, 2L, 7L, null, actual,
                null, "tester", created, created.plusMinutes(2));
    }

    private void rows(Row... rows) {
        when(deployments.latestForTarget(LINE, "TEST", PROJECT, target.deployTarget())).thenReturn(List.of(rows));
    }
}
