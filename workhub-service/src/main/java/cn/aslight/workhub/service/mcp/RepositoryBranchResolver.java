package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.IntakeTestDeploymentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.Binding;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.Plan;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.Row;
import cn.aslight.workhub.service.agent.AgentCodePolicy;
import cn.aslight.workhub.service.agent.AgentJenkinsClient;
import cn.aslight.workhub.service.agent.AgentJenkinsPolicy;
import cn.aslight.workhub.service.intake.GitlabRepositoryService;
import cn.aslight.workhub.service.system.GitlabSettingsService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static cn.aslight.workhub.model.intake.IntakeTestDeployment.environmentParameter;

/** 员工 MCP 排查的分支选择。只使用已授权的项目身份和服务端记录，不触发提测或构建。 */
@Service
public class RepositoryBranchResolver {
    private static final Logger log = LoggerFactory.getLogger(RepositoryBranchResolver.class);
    private final GitlabSettingsService gitlab;
    private final GitlabRepositoryService repositories;
    private final IntakeMapper intakes;
    private final BusinessLineMapper lines;
    private final IntakeTestDeploymentMapper deployments;
    private final SysConfigService configs;
    private final AgentJenkinsPolicy policies;
    private final AgentJenkinsClient jenkins;
    private final ObjectMapper json;

    public RepositoryBranchResolver(GitlabSettingsService gitlab, GitlabRepositoryService repositories,
                                    IntakeMapper intakes, BusinessLineMapper lines,
                                    IntakeTestDeploymentMapper deployments, SysConfigService configs,
                                    AgentJenkinsPolicy policies, AgentJenkinsClient jenkins, ObjectMapper json) {
        this.gitlab = gitlab;
        this.repositories = repositories;
        this.intakes = intakes;
        this.lines = lines;
        this.deployments = deployments;
        this.configs = configs;
        this.policies = policies;
        this.jenkins = jenkins;
        this.json = json;
    }

    public record Selection(String branch, String source, String deploymentSha) {}

    public Selection resolve(String businessLineCode, String environmentCode, boolean production,
                             String projectPath, Long intakeId, String bindingId) {
        if (production) {
            return new Selection(gitlab.productionBranch(), "PRODUCTION_DEFAULT", null);
        }
        Binding target = binding(businessLineCode, environmentCode, projectPath, bindingId);
        if (target == null && (intakeId == null || bindingId != null)) {
            throw unresolved(businessLineCode, environmentCode, projectPath);
        }
        if (intakeId != null) {
            String branch = developmentBranch(businessLineCode, projectPath, intakeId, target);
            Selection deployed = target == null ? null : deployment(target, true);
            return new Selection(branch, "REQUIREMENT", deployed == null ? null : deployed.deploymentSha());
        }
        Selection deployed = deployment(target, false);
        if (deployed == null) {
            throw new IllegalArgumentException("无法核实该目标的最新测试发布，请核对部署记录和 Jenkins 构建，或指定需求。");
        }
        return deployed;
    }

    private String developmentBranch(String lineCode, String projectPath, Long intakeId, Binding target) {
        var intake = intakes.findById(intakeId);
        var line = lines.findByCode(lineCode);
        String group = line == null || line.getGitlabGroupName() == null ? ""
                : line.getGitlabGroupName().trim().replaceAll("/+$", "");
        if (intake == null || Boolean.TRUE.equals(intake.getDeleted()) || !lineCode.equals(intake.getBusinessLineCode())
                || group.isBlank() || !projectPath.regionMatches(true, 0, group + "/", 0, group.length() + 1)
                || !involves(intake.getLatestDevelopmentDraftJson(), lineCode, projectPath.substring(0, group.length()),
                        projectPath, target)) {
            throw new IllegalArgumentException("无法确认当前需求与仓库的关联，请核对需求、业务线和涉及系统。");
        }
        String branch = intake.getDevelopmentBranchName();
        if (branch == null || branch.isBlank()) {
            throw new IllegalArgumentException("需求缺少研发分支，请先核对需求研发分支。");
        }
        AgentCodePolicy.branch(branch);
        return branch;
    }

    /** 与需求测试上下文同源。优先按精确路径和测试绑定关联，展示名必须能唯一反查到目标项目。 */
    private boolean involves(String draft, String lineCode, String group, String project, Binding target) {
        if (draft == null || draft.isBlank()) return false;
        Set<String> names = new HashSet<>();
        try {
            JsonNode analysis = json.readTree(draft);
            if (analysis.hasNonNull("businessLineCode") && !lineCode.equals(analysis.path("businessLineCode").asText())) {
                return false;
            }
            if (!analysis.path("workItems").isArray()) return false;
            for (JsonNode item : analysis.path("workItems")) {
                if (!item.path("systemTags").isArray()) continue;
                for (JsonNode tag : item.path("systemTags")) {
                    if (!tag.isString()) continue;
                    String system = tag.asText().trim();
                    if (project.equals(system) || project.equals(group + "/" + system)
                            || target != null && system.equals(target.systemName())) return true;
                    if (!system.isBlank() && !system.contains("/")) names.add(system);
                }
            }
        } catch (JacksonException ex) {
            log.warn("无法解析需求涉及系统，已停止选择研发分支");
            return false;
        }
        return !names.isEmpty() && uniqueSystemName(lineCode, group, project, names);
    }

    private boolean uniqueSystemName(String lineCode, String group, String project, Set<String> names) {
        List<GitlabRepositoryService.GitlabProjectSystem> systems;
        try {
            systems = repositories.listGroupProjectSystems(lineCode);
        } catch (RuntimeException ex) {
            log.warn("无法核实需求涉及系统的 GitLab 展示名。异常类型={}", ex.getClass().getSimpleName());
            return false;
        }
        var matches = systems.stream().filter(s -> project.equals(s.pathWithNamespace())).toList();
        if (matches.size() != 1) return false;
        String name = matches.getFirst().systemName();
        // 同名项目、或显示名恰好是组内另一项目路径时，不能据此认定关联。
        return names.contains(name) && systems.stream().noneMatch(s -> !project.equals(s.pathWithNamespace())
                && (name.equals(s.systemName()) || (group + "/" + name).equals(s.pathWithNamespace())));
    }

    /** 同一业务线、环境、仓库下已启用的绑定；不区分绑定编号时可能有多个。 */
    private List<Binding> candidates(String lineCode, String environment, String project) {
        String raw = configs.findPlainValue("intake.testDeploy", "bindings");
        if (raw == null || raw.isBlank()) return List.of();
        try {
            Binding[] bindings = json.readValue(raw, Binding[].class);
            if (bindings == null) return List.of();
            return Arrays.stream(bindings)
                    .filter(b -> b != null && b.enabled() && lineCode.equals(b.businessLineCode())
                            && environment.equalsIgnoreCase(b.environmentCode()) && project.equals(b.projectPath()))
                    .toList();
        } catch (JacksonException ex) {
            log.warn("无法解析测试发布绑定，未采用发布分支");
            return List.of();
        }
    }

    private Binding binding(String lineCode, String environment, String project, String bindingId) {
        var matches = candidates(lineCode, environment, project).stream()
                .filter(b -> bindingId == null || bindingId.equals(b.id()))
                .toList();
        if (matches.size() != 1) return null;
        Binding target = matches.getFirst();
        if (target.id() == null || target.id().isBlank() || target.deployTarget() == null || target.deployTarget().isBlank()
                || target.systemName() == null || target.systemName().isBlank()) return null;
        return target;
    }

    /** 旧环境与 K8s 目标并存时同一仓库会有多个绑定，把候选编号告诉调用方，便于补传 bindingId。 */
    private IllegalArgumentException unresolved(String lineCode, String environment, String project) {
        var ids = candidates(lineCode, environment, project).stream().map(Binding::id)
                .filter(id -> id != null && !id.isBlank()).toList();
        if (ids.size() <= 1) {
            return new IllegalArgumentException("无法唯一定位测试发布目标，请核对业务线、环境、仓库和绑定编号，或指定需求。");
        }
        return new IllegalArgumentException("该仓库在此环境登记了多个测试发布目标（" + String.join("、", ids)
                + "），请传 bindingId 指定其中一个，或指定需求。");
    }

    /** 只看当前目标的最新证据。分支取合测后的业务代码分支，公共依赖 publicBranch 不参与选择。 */
    private Selection deployment(Binding target, boolean optional) {
        try {
            List<Row> rows = deployments.latestForTarget(target.businessLineCode(), target.environmentCode(),
                    target.projectPath(), target.deployTarget());
            if (rows.isEmpty()) return null;
            Row last = rows.getFirst();
            if (!"SUCCESS".equals(last.status()) || last.activeKey() != null || last.buildNumber() == null
                    || last.buildNumber() < 1 || last.actualSha() == null || !last.actualSha().matches("[a-f0-9]{40}([a-f0-9]{24})?")) {
                return null;
            }
            if (rows.size() > 1) {
                Row previous = rows.get(1);
                if (!last.updatedAt().isAfter(previous.updatedAt()) || !last.createdAt().isAfter(previous.createdAt())
                        || previous.updatedAt().isAfter(last.createdAt())) return null;
            }
            Plan plan = json.readValue(last.planJson(), Plan.class);
            if (plan == null || !target.equals(plan.binding()) || !last.actualSha().equals(plan.expectedSha())) return null;
            AgentCodePolicy.branch(plan.branch());
            if (!latestBuildMatches(target, last.buildNumber(), optional)) return null;
            return new Selection(plan.branch(), "TEST_DEPLOYMENT", last.actualSha());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("发布核验已中断，请重试。");
        } catch (ExecutionException | TimeoutException | RuntimeException ex) {
            // 凭据解析、数据库或 Jenkins 的异常可能包含连接信息，不能转发给 MCP 调用方。
            log.warn("无法核验最新测试发布，未采用发布分支。异常类型={}", ex.getClass().getSimpleName());
            return null;
        }
    }

    /** 防止平台外构建覆盖旧成功记录。仅向已登记的同一实例发起一次只读查询。 */
    private boolean latestBuildMatches(Binding target, long number, boolean optional)
            throws ExecutionException, InterruptedException, TimeoutException {
        var instance = policies.current().instances().stream()
                .filter(i -> i.enabled() && i.id().equals(target.instanceId())).findFirst().orElse(null);
        if (instance == null || target.baseUrl() == null || target.jobName() == null) return false;
        URI base = URI.create(instance.baseUrl().replaceAll("/+$", "") + "/");
        if (!base.equals(URI.create(target.baseUrl().replaceAll("/+$", "") + "/"))) return false;
        var endpoint = new AgentJenkinsClient.Target(base, List.of(target.jobName()), instance.userName(),
                configs.requireSecretValue(instance.credentialGroup(), instance.tokenKey()));
        // 容器任务一个 Job 管多个命名空间，别的命名空间的构建不改变本目标的结论
        if (target.kubernetes()) return latestNamespacedBuildMatches(target, number, optional, endpoint);
        var check = new FutureTask<>(() -> jenkins.jobDetail(endpoint));
        Thread.ofVirtual().start(check);
        try {
            JsonNode job = check.get(optional ? 1 : 5, TimeUnit.SECONDS);
            JsonNode build = job.path("lastBuild");
            return target.jobName().equals(job.path("fullName").asText()) && build.path("number").asLong(-1) == number
                    && build.path("building").isBoolean() && !build.path("building").asBoolean()
                    && "SUCCESS".equals(build.path("result").asText());
        } finally {
            check.cancel(true);
        }
    }

    /** 只看环境参数等于本目标的最新一次构建；最近 100 次里找不到本目标的构建时不认定。 */
    private boolean latestNamespacedBuildMatches(Binding target, long number, boolean optional, AgentJenkinsClient.Target endpoint)
            throws ExecutionException, InterruptedException, TimeoutException {
        String environment = environmentParameter(target);
        var check = new FutureTask<>(() -> jenkins.recentBuilds(endpoint));
        Thread.ofVirtual().start(check);
        try {
            for (JsonNode build : check.get(optional ? 1 : 5, TimeUnit.SECONDS).path("builds")) {
                if (!target.deployTarget().equals(AgentJenkinsClient.parameterValue(build, environment))) continue;
                return build.path("number").asLong(-1) == number
                        && build.path("building").isBoolean() && !build.path("building").asBoolean()
                        && "SUCCESS".equals(build.path("result").asText());
            }
            return false;
        } finally {
            check.cancel(true);
        }
    }
}
