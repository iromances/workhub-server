package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.*;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.intake.*;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.*;
import cn.aslight.workhub.service.agent.*;
import cn.aslight.workhub.service.system.GitlabSettingsService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;
import static cn.aslight.workhub.model.intake.IntakeTestDeployment.*;

/** 提测只操作已登记的测试 Job；合测只写自有测试分支，生产和研发分支均不修改。 */
@Service
public class IntakeTestDeploymentService {
    /** 容器任务里会改变发布语义的两个开关，提测只会把它们显式关掉。 */
    private static final Set<String> SAFETY_PARAMETERS = Set.of("CHECK_ONLY", "FORCE_DEPLOY");
    private final IntakeTestDeploymentMapper deployments;
    private final IntakeMapper intakes;
    private final DevelopmentAnalysisMapper analyses;
    private final BusinessLineMapper lines;
    private final SysConfigService configs;
    private final GitlabSettingsService settings;
    private final AgentJenkinsPolicy policies;
    private final AgentJenkinsClient jenkins;
    private final IntakeTestInputConfirmation inputs;
    private final AgentGitLabClient gitlab;
    private final ObjectMapper json;
    private final IntakeReleaseBranches branches;

    public IntakeTestDeploymentService(IntakeTestDeploymentMapper deployments, IntakeMapper intakes,
            DevelopmentAnalysisMapper analyses, BusinessLineMapper lines, SysConfigService configs,
            AgentJenkinsPolicy policies, AgentJenkinsClient jenkins, AgentGitLabClient gitlab, ObjectMapper json) {
        this(deployments, intakes, analyses, lines, configs, policies, jenkins, gitlab, json, new GitlabSettingsService(configs));
    }

    @Autowired
    IntakeTestDeploymentService(IntakeTestDeploymentMapper deployments, IntakeMapper intakes,
            DevelopmentAnalysisMapper analyses, BusinessLineMapper lines, SysConfigService configs,
            AgentJenkinsPolicy policies, AgentJenkinsClient jenkins, AgentGitLabClient gitlab, ObjectMapper json,
            GitlabSettingsService settings) {
        this.settings = settings;
        this.deployments=deployments; this.intakes=intakes; this.analyses=analyses; this.lines=lines;
        this.configs=configs; this.policies=policies; this.jenkins=jenkins; this.gitlab=gitlab; this.json=json;
        this.branches = new IntakeReleaseBranches(gitlab, this::resolveRepository);
        this.inputs = new IntakeTestInputConfirmation(deployments, jenkins);
    }

    /** 标签决定推荐项。额外系统及跨业务线中台必须由该目标的绑定显式授权。 */
    public Catalog catalog(Long intakeId) {
        var intake = requireIntake(intakeId);
        return new Catalog(intake.getBusinessLineCode(), intake.getDevelopmentBranchName(),
                List.copyOf(systems(intakeId)), bindings(intakeId));
    }

    public List<Binding> bindings(Long intakeId) {
        var intake = requireIntake(intakeId);
        String raw = configs.findPlainValue("intake.testDeploy", "bindings");
        if (raw == null || raw.isBlank()) return List.of();
        var systems = systems(intakeId);
        var result = new LinkedHashMap<String, Binding>();
        for (var binding : json.readValue(raw, Binding[].class)) {
            if (!binding.enabled() || !allowed(binding, intake.getBusinessLineCode(), systems)) continue;
            validateBinding(binding);
            if (result.putIfAbsent(binding.id(), binding) != null)
                throw new IllegalArgumentException("测试目标绑定编号不唯一，请核对配置");
        }
        return List.copyOf(result.values());
    }

    private static boolean allowed(Binding b, String line, Set<String> tags) {
        if (line == null || line.isBlank()) return false;
        var policy = b.policy();
        if (line.equals(b.businessLineCode()))
            return tags.contains(b.systemName()) || policy != null && policy.allowAdditional();
        return policy != null && policy.sharedWith() != null && policy.sharedWith().contains(line);
    }

    /** 入口、补发和调度使用同一套目标及需求校验。 */
    public Binding validateRequest(Long intakeId, Request request) {
        var binding = validateSelection(intakeId, request);
        validateJob(binding, target(binding), Map.of());
        return binding;
    }

    private Binding validateSelection(Long intakeId, Request request) {
        if (request == null || request.bindingId() == null) throw new IllegalArgumentException("请选择已配置的测试发布目标");
        var binding = bindings(intakeId).stream().filter(b -> b.id().equals(request.bindingId())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("需求没有该测试发布绑定，未触发构建"));
        var primary = requireIntake(intakeId);
        var ids = sourceIds(intakeId, request);
        for (Long id : ids) {
            var source = requireIntake(id);
            IntakeAnalysisGuard.requireIdle(source.getAnalysisPhase());
            if (!Objects.equals(primary.getBusinessLineCode(), source.getBusinessLineCode())
                    || !intakeId.equals(id) && !systems(id).contains(binding.systemName()))
                throw new IllegalArgumentException("合测需求必须属于同一业务线且涉及所选系统");
            if (!Set.of("开发完成", "测试中", "开发中").contains(source.getDemandStatus()))
                throw new IllegalArgumentException("仅开发中、开发完成或测试中的需求可发布测试");
            requireDevelopmentBranch(source.getDevelopmentBranchName());
        }
        if (hasPrevious(request)) {
            var previous = requirePrevious(intakeId, request.previousId());
            var plan = plan(previous);
            if (!plan.binding().equals(binding) || !plan.sources().stream().map(Source::intakeId).toList().equals(ids))
                throw new IllegalArgumentException("重新发布须沿用原批次的测试目标和需求，新增合测请新建批次");
            if (previous.activeKey() != null) throw new IllegalArgumentException("原发布仍在进行或结果待核实，不能重复发布");
            if (request.retryOriginal() && !retryable(previous.status()))
                throw new IllegalArgumentException("仅已失败、已取消或版本不符的发布可按原提交重试");
        } else if (request.retryOriginal()) throw new IllegalArgumentException("原版重试必须指定原发布记录");
        return binding;
    }

    private static boolean hasPrevious(Request request) {
        return request.previousId() != null && !request.previousId().isBlank();
    }

    private static boolean retryable(String status) {
        return Set.of("FAILED", "ABORTED", "VERSION_MISMATCH").contains(status);
    }

    @Transactional
    public View submit(Long intakeId, Request request, String actor) {
        return register(intakeId, Collections.singletonList(request), actor, false).getFirst();
    }

    @Transactional
    public List<View> submitBatch(Long intakeId, List<Request> requests, String actor) {
        return register(intakeId, requests, actor, false);
    }

    /** 完整提测开启新轮次，即使本次没有构建也不沿用上次就绪状态。 */
    @Transactional
    public List<View> submitForReview(Long intakeId, List<Request> requests, String actor) {
        return register(intakeId, requests, actor, true);
    }

    private List<View> register(Long intakeId, List<Request> requests, String actor, boolean newCycle) {
        if (requests == null || !newCycle && requests.isEmpty() || requests.size() > 20)
            throw new IllegalArgumentException("一次发布请选择 1 到 20 个系统");
        var primary = requireIntake(intakeId);
        var systems = new HashSet<String>();
        var jobs = new HashSet<String>();
        var resources = new TreeSet<String>();
        var pending = new LinkedHashMap<String, Plan>();
        for (var request : requests) {
            Binding binding = validateSelection(intakeId, request);
            if (!systems.add(binding.systemName()) || !jobs.add(jobKey(binding)))
                throw new IllegalArgumentException("一次发布不能重复选择同一系统或 Jenkins Job");
            var previous = hasPrevious(request) ? plan(requirePrevious(intakeId, request.previousId())) : null;
            var sources = sourceIds(intakeId, request).stream().map(this::requireIntake).toList();
            String id = UUID.randomUUID().toString();
            var plan = branches.freeze(id, repository(binding), binding, request, primary, sources, previous);
            validateJob(binding, target(binding), parameters(plan));
            pending.put(id, plan);
            if (resource(binding) != null) resources.add(resource(binding));
        }

        String batch = UUID.randomUUID().toString();
        deployments.lockCycle(intakeId, batch);
        if (newCycle) deployments.changeCycle(intakeId, batch);
        String cycle = newCycle ? batch : deployments.lockedCycle(intakeId);
        resources.forEach(deployments::lockResource);
        for (String system : systems) {
            if (deployments.activeSystem(intakeId, system) != null)
                throw new IllegalArgumentException(system + " 已有发布进行中或待核实，未重复触发");
        }
        List<View> result = new ArrayList<>();
        pending.forEach((id, plan) -> {
            var binding = plan.binding();
            var row = new Row(id, intakeId, jobKey(binding), json.writeValueAsString(plan), "PENDING",
                    null, null, null, null, "等待准备测试发布", actor, null, null);
            try {
                deployments.insert(row);
            } catch (DuplicateKeyException ex) {
                throw new IllegalArgumentException("该测试系统已有发布进行中或待核实，未重复触发");
            }
            int gap = binding.policy() == null || binding.policy().cooldownSeconds() == null
                    ? 10 : binding.policy().cooldownSeconds();
            deployments.addItem(new ReleaseItem(id, intakeId, cycle, batch, binding.systemName(),
                    resource(binding), gap, "PENDING", null, null, null));
            if (IntakeTestInputConfirmation.eligible(binding)) deployments.armInput(id);
            result.add(view(deployments.find(id)));
        });
        if (!newCycle) deployments.resetSupplementReview(intakeId, cycle);
        return List.copyOf(result);
    }

    private static String jobKey(Binding b) { return b.instanceId() + ":" + b.jobName(); }

    private static String resource(Binding b) {
        if (b.policy() != null && b.policy().publicGroup() != null)
            return "public:" + b.policy().publicGroup().toLowerCase(Locale.ROOT);
        return publicBranchParameters(b).isEmpty() ? null : "instance:" + b.instanceId().toLowerCase(Locale.ROOT);
    }

    public List<View> history(Long intakeId) { return history(intakeId, 1); }

    @Transactional(readOnly = true)
    public List<View> history(Long intakeId, int page) {
        requireIntake(intakeId);
        if (page < 1) throw new IllegalArgumentException("发布历史页码无效");
        var rows = deployments.history(intakeId, (page - 1L) * 20);
        if (rows.isEmpty()) return List.of();
        var items = new HashMap<String, ReleaseItem>();
        for (var item : deployments.historyItems(rows.stream().map(Row::id).toList())) items.put(item.deploymentId(), item);
        return rows.stream().map(row -> view(row, items.get(row.id()))).toList();
    }

    /** 汇总只使用本轮各系统的最后一次尝试，不依赖最近 20 条历史或主需求状态。 */
    @Transactional(readOnly = true)
    public Board board(Long intakeId) {
        requireIntake(intakeId);
        String cycle = deployments.cycle(intakeId);
        if (cycle == null) return new Board(null, "EMPTY", 0, List.of());
        List<ReleaseView> systems = deployments.currentItems(intakeId, cycle).stream().map(this::releaseView).toList();
        int ready = (int) systems.stream().filter(system -> "READY".equals(system.status())).count();
        var states = systems.stream().map(ReleaseView::status).toList();
        String status = systems.isEmpty() ? "EMPTY" : ready == systems.size() ? "READY"
                : states.contains("UNKNOWN") ? "UNKNOWN"
                : states.stream().anyMatch(s -> retryable(s) || "SUPERSEDED".equals(s)) ? "FAILED"
                : states.stream().anyMatch(s -> !"READY".equals(s) && !"HEALTH".equals(s)) ? "RUNNING" : "HEALTH";
        return new Board(cycle, status, ready, systems);
    }

    private ReleaseView releaseView(ReleaseItem item) {
        var view = view(deployments.find(item.deploymentId()));
        String status = view.status();
        String reason = view.message();
        if ("PENDING".equals(status)) {
            var wait = deployments.waitingReason(view.id());
            if (wait != null) reason = wait;
        } else if ("SUCCESS".equals(status)) {
            var binding = view.plan().binding();
            var latest = deployments.latestForTarget(binding.businessLineCode(), binding.environmentCode(),
                    binding.projectPath(), binding.deployTarget());
            if (view.actualSha() == null || !view.actualSha().equals(view.plan().expectedSha())) {
                status = "VERSION_MISMATCH";
                reason = "尚未核实实际构建版本";
            } else if (latest.isEmpty() || !latest.getFirst().id().equals(view.id())) {
                status = "SUPERSEDED";
                reason = "该目标已有其他发布，原版本不再代表当前环境";
            } else if (Set.of("MANUAL", "JENKINS").contains(item.healthStatus())) {
                status = "READY";
                reason = item.healthNote();
            } else {
                status = "HEALTH";
                reason = "版本已核对，等待应用健康检查";
            }
        }
        return new ReleaseView(view, item, status, reason,
                retryable(view.status()) && IntakeReleaseBranches.hasFrozenVersions(view.plan()));
    }

    @Transactional
    public Board confirmHealth(Long intakeId, String deploymentId, HealthRequest request, String actor) {
        String note = request == null || request.note() == null ? "" : request.note().trim();
        if (note.isBlank() || note.length() > 1000)
            throw new IllegalArgumentException("请填写已核实的健康检查结果，最多 1000 字");
        String cycle = deployments.lockedCycle(intakeId);
        var current = deployments.currentItems(intakeId, cycle).stream()
                .filter(item -> deploymentId.equals(item.deploymentId())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("只能核实当前轮次各系统的最新发布"));
        if (!"HEALTH".equals(releaseView(current).status())
                || deployments.recordHealth(deploymentId, "MANUAL", actor, note) != 1)
            throw new IllegalArgumentException("仅版本已通过且待健康检查的发布可登记，请刷新重试");
        return board(intakeId);
    }

    /** 只执行已提交意图，提交前落 SUBMITTING；中断或超时不自动重新触发。 */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void watch() {
        deployments.markInterrupted();
        var page = deployments.pending();
        while (!page.isEmpty()) {
            watchPage(page);
            if (page.size() != IntakeTestDeploymentMapper.POLL_PAGE_SIZE) break;
            page = deployments.pendingAfter(page.getLast());
        }
    }

    private void watchPage(List<Row> page) {
        for (var row : page) {
            try {
                if ("PENDING".equals(row.status())) {
                    if (deployments.claim(row.id()) == 1) prepare(deployments.find(row.id()));
                } else observe(row);
            } catch (RuntimeException ex) {
                var current = deployments.find(row.id());
                if (current == null || current.activeKey() == null || "UNKNOWN".equals(current.status())) continue;
                boolean preparing = "PREPARING".equals(current.status());
                save(current, plan(current), preparing ? "FAILED" : "UNKNOWN", current.queueId(),
                        current.buildNumber(), current.actualSha(), safeMessage(ex), preparing);
            }
        }
    }

    private void prepare(Row row) {
        var plan = plan(row);
        var binding = plan.binding();
        requireCurrent(row, plan);
        var target = target(binding);
        validateJob(binding, target, parameters(plan));
        plan = branches.prepare(row.id(), repository(binding), plan);
        requireCurrent(row, plan);
        row = save(row, plan, "SUBMITTING", null, null, null, "正在提交测试构建", false);
        if (row == null) return;
        try {
            long queue = jenkins.submit(target, IntakeTestDeployment.parameters(plan));
            save(row, plan, "QUEUED", queue, null, null, "已提交 Jenkins，等待测试构建", false);
        } catch (AgentJenkinsClient.SubmissionRejected ex) {
            save(row, plan, "FAILED", null, null, null, safeMessage(ex), true);
        }
    }

    private void observe(Row row) {
        var plan = plan(row);
        requireCurrent(row, plan);
        var target = target(plan.binding());
        var parameters = IntakeTestDeployment.parameters(plan);
        Long number = row.buildNumber();
        if (number == null) {
            var queue = jenkins.queue(target, row.queueId(), parameters);
            if ("EXPIRED".equals(queue.state())) number = jenkins.buildForQueue(target, row.queueId());
            else {
                if (!queue.parametersMatch()) throw new IllegalStateException("Jenkins 队列参数与测试发布不一致");
                if ("CANCELLED".equals(queue.state())) {
                    save(row, plan, "ABORTED", row.queueId(), null, null, "测试构建已取消", true); return;
                }
                number = queue.buildNumber();
                if (number == null) return;
            }
            if (number == null) throw new IllegalStateException("队列已过期且未定位到原构建，请人工核对");
        }
        var build = jenkins.build(target, number, parameters);
        if (!build.parametersMatch() || !Objects.equals(row.queueId(), build.queueId()))
            throw new IllegalStateException("Jenkins 构建参数或队列不一致，请人工核对");
        if ("RUNNING".equals(build.state())) {
            Row current = row.buildNumber() != null ? row
                    : save(row, plan, "RUNNING", row.queueId(), number, null, IntakeTestInputConfirmation.RUNNING, false);
            if (current == null) return;
            String message = inputs.observe(current, plan.binding(), target,
                    () -> matchesRelease(current, plan, target, parameters));
            if (!message.equals(current.message()))
                save(current, plan, "RUNNING", current.queueId(), number, null, message, false);
            return;
        }
        if (!"FINISHED".equals(build.state())) throw new IllegalStateException("构建状态尚不能确认");
        if (!"SUCCESS".equals(build.result())) {
            save(row, plan, "FAILED", row.queueId(), number, null,
                    "Jenkins " + build.result() + "；请查看构建日志（含脚本平台和部署步骤）", true); return;
        }
        String actual = jenkins.repositoryRevision(target, number, plan.binding().projectPath());
        boolean verified = Objects.equals(plan.expectedSha(), actual) && actual != null;
        var actualPublic = new LinkedHashMap<String, String>();
        if (plan.choice() != null) {
            for (var entry : publicRepositories(plan.binding()).entrySet()) {
                String revision = jenkins.repositoryRevision(target, number, entry.getValue());
                if (revision != null && revision.matches("[a-f0-9]{40}([a-f0-9]{24})?")) actualPublic.put(entry.getKey(), revision);
                if (revision == null || !revision.equals(plan.choice().publicShas().get(entry.getKey()))) verified = false;
            }
        }
        var observed = new Plan(plan.binding(), plan.sources(), plan.branch(), plan.baseSha(), plan.previousId(),
                plan.expectedSha(), plan.choice(), Map.copyOf(actualPublic));
        String stage = verified && plan.binding().policy() != null ? plan.binding().policy().healthStage() : null;
        boolean healthy = false;
        if (stage != null && !stage.isBlank()) {
            try {
                healthy = jenkins.healthStageSucceeded(target, number, stage);
            } catch (AgentJenkinsClient.ClientFailure ignored) {
                // 流水线明细不可用不改变已经核实的构建结果，保留待健康核验。
            }
        }
        var saved = save(row, observed, verified ? "SUCCESS" : "VERSION_MISMATCH", row.queueId(), number, actual,
                verified ? "Jenkins 构建成功，已核对业务及已映射的 public 版本"
                        : "Jenkins 成功，但业务或 public 版本与预期不一致或无法核实", true);
        if (saved != null && healthy)
            deployments.recordHealth(row.id(), "JENKINS", "Jenkins", "构建 #" + number + " 阶段通过 · " + stage);
    }

    /** 等待确认期间可能已经改分支、切环境或重配 Job，发送前以原发布快照逐项复核。 */
    private boolean matchesRelease(Row row, Plan plan, AgentJenkinsClient.Target original, Map<String, String> parameters) {
        var binding = plan.binding();
        requireCurrent(row, plan, true);
        var current = target(binding);
        if (!current.equals(original) || !Objects.equals(row.activeKey(), binding.instanceId() + ":" + binding.jobName()))
            return false;
        validateJob(binding, current, parameters);
        var branch = gitlab.branch(repository(binding), plan.branch());
        if (branch == null || branch.defaultBranch() || !plan.branch().equals(branch.name()) || plan.expectedSha() == null
                || plan.branch().startsWith("test/") && branch.protectedBranch()
                || !plan.expectedSha().equals(branch.sha())) return false;
        branches.requirePublicVersions(plan);
        return jenkins.matchesRunningTestBuild(current, row.buildNumber(), row.queueId(), parameters);
    }

    private Row save(Row row, Plan plan, String status, Long queue, Long number, String sha, String message, boolean terminal) {
        String base = plan.binding().baseUrl();
        if (terminal && number != null && IntakeTestInputConfirmation.eligible(plan.binding())) {
            var confirmation = deployments.inputConfirmation(row.id());
            if (confirmation != null && "ACCEPTED".equals(confirmation.reasonCode()))
                message = "已自动确认测试发布。" + message;
        }
        String url = number != null ? base + "job/" + plan.binding().jobName() + "/" + number + "/"
                : queue != null ? base + "queue/item/" + queue + "/" : null;
        var next = new Row(row.id(), row.intakeId(), terminal ? null : row.activeKey(), json.writeValueAsString(plan),
                status, queue, number, url, sha, message, row.requestedBy(), row.createdAt(), row.updatedAt());
        // 其他巡检者可能已收到终态，迟到的 RUNNING 不得重新占用活动键或覆盖回执。
        if (deployments.update(next) != 1) return null;
        deployments.updateReview(next, plan.binding().environmentCode());
        if (terminal && IntakeTestInputConfirmation.eligible(plan.binding())) deployments.closeInput(row.id());
        return next;
    }

    private void requireCurrent(Row row, Plan plan) {
        requireCurrent(row, plan, false);
    }

    private void requireCurrent(Row row, Plan plan, boolean confirming) {
        if (!bindings(row.intakeId()).contains(plan.binding())) throw new IllegalArgumentException("测试绑定已变化，停止原发布");
        String line = plan.choice() == null ? plan.binding().businessLineCode() : plan.choice().businessLineCode();
        for (var source : plan.sources()) {
            var intake = requireIntake(source.intakeId());
            boolean primary = source.intakeId().equals(row.intakeId());
            String original = primary && plan.choice() != null ? plan.choice().developmentBranch() : source.branch();
            if (!Objects.equals(original, intake.getDevelopmentBranchName()) || !Objects.equals(line, intake.getBusinessLineCode()))
                throw new IllegalArgumentException("需求归属或开发分支已变化，请核对原测试发布");
            if (confirming || "PREPARING".equals(row.status())) {
                IntakeAnalysisGuard.requireIdle(intake.getAnalysisPhase());
                if (!Set.of("开发中", "开发完成", "测试中").contains(intake.getDemandStatus())
                        || !primary && !systems(source.intakeId()).contains(plan.binding().systemName()))
                    throw new IllegalArgumentException("需求状态或涉及系统已变化，未自动确认");
            }
        }
    }

    static void validateBinding(Binding b) {
        String env = b.environmentCode() == null ? "" : b.environmentCode().trim().toUpperCase(Locale.ROOT);
        String prefix = env.toLowerCase(Locale.ROOT) + "-";
        boolean kubernetes = isKubernetes(b);
        // 容器任务没有部署主机，目标由命名空间确定，不要求 serverAddress。
        boolean addressMissing = !kubernetes && (b.serverAddress() == null || b.serverAddress().isBlank());
        // 目标：容器任务是命名空间，按环境前缀命名（test-ol、sit-ol）；旧环境任务是 Job 环境参数里的一个选项（主机或别名），
        // 提交时原样传给 Jenkins，所以只要不是生产目标即可，是否在选项里由 validateJob 对照 Job 定义核实。
        boolean targetMissing = b.deployTarget() == null || b.deployTarget().isBlank() || productionLike(b.deployTarget())
                || kubernetes && !b.deployTarget().startsWith(prefix);
        // 测试 Job：以 test- 开头，或沿用按环境前缀命名的写法（sit-xxx）。容器任务一个 Job 管多个命名空间，Job 名不带环境字样；
        // 智能柜、叉车的旧环境任务也是 test- 前缀、用环境参数区分 SIT/DEV/测试主机。
        boolean jobMissing = b.jobName() == null || !b.jobName().matches("(test-|" + Pattern.quote(prefix) + ")[A-Za-z0-9_-]+");
        boolean legacyPublic = b.jobParameters() == null || b.jobParameters().publicBranches() == null;
        if (env.isEmpty() || productionLike(env) || productionLike(b.serverAddress()) || jobMissing || targetMissing || addressMissing
                || legacyPublic && (b.publicBranch() == null || b.publicBranch().isBlank()))
            throw new IllegalArgumentException("提测只允许明确登记的非生产测试 Job 和测试目标，禁止生产发布");
        if (b.id() == null || b.id().isBlank() || b.instanceId() == null || b.instanceId().isBlank()
                || b.systemName() == null || b.systemName().isBlank() || b.systemName().length() > 191
                || b.instanceId().length() > 180 || jobKey(b).length() > 200)
            throw new IllegalArgumentException("测试系统、实例或绑定编号缺失或过长");
        validateParameters(b);
        publicBranchParameters(b).values().forEach(AgentCodePolicy::branch);
        if (b.policy() == null) return;
        var policy = b.policy();
        if (policy.cooldownSeconds() != null && (policy.cooldownSeconds() < 0 || policy.cooldownSeconds() > 86400)
                || policy.publicGroup() != null && !policy.publicGroup().matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,179}")
                || policy.healthStage() != null && policy.healthStage().length() > 200)
            throw new IllegalArgumentException("测试发布的共享组、间隔或健康阶段配置无效");
        var paths = new HashSet<String>();
        for (var entry : publicRepositories(b).entrySet()) {
            String path = entry.getValue();
            if (!publicBranchParameters(b).containsKey(entry.getKey()) || path == null
                    || !path.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+")
                    || path.equals(b.projectPath()) || !paths.add(path))
                throw new IllegalArgumentException("public 参数与仓库映射无效或重复");
        }
    }

    /** 名字里带 prod 的目标按生产对待，宁可拒绝。 */
    static boolean productionLike(String target) {
        return target != null && target.toLowerCase(Locale.ROOT).contains("prod");
    }

    /** 平台与参数映射的结构预检：参数名合法、几类参数不重名，预演和强制覆盖只能是关闭。 */
    static void validateParameters(Binding b) {
        String platform = b.platform() == null || b.platform().isBlank() ? PLATFORM_VM : b.platform().trim().toUpperCase();
        if (!Set.of(PLATFORM_VM, PLATFORM_K8S).contains(platform))
            throw new IllegalArgumentException("未知的测试发布平台：" + b.platform());
        if (isKubernetes(b) && (b.jobParameters() == null || b.jobParameters().environment() == null || b.jobParameters().environment().isBlank()))
            throw new IllegalArgumentException("容器任务绑定必须声明环境参数名");
        var owners = new HashMap<String, String>();
        for (var entry : Map.of("分支参数", branchParameter(b), "环境参数", environmentParameter(b)).entrySet())
            requireParameterName(owners, entry.getKey(), entry.getValue());
        for (var entry : publicBranchParameters(b).entrySet()) requireParameterName(owners, "公共依赖分支参数", entry.getKey());
        for (String reserved : SAFETY_PARAMETERS) {
            if (owners.containsKey(reserved)) {
                throw new IllegalArgumentException(reserved + " 是提测保留开关，不能映射为分支或环境参数");
            }
        }
        for (var entry : fixedParameters(b).entrySet()) {
            requireParameterName(owners, "固定参数", entry.getKey());
            String value = entry.getValue();
            if (value == null || value.length() > 4000 || value.indexOf('\0') >= 0)
                throw new IllegalArgumentException("Jenkins 固定参数非法：" + entry.getKey());
            if (SAFETY_PARAMETERS.contains(entry.getKey()) && !"false".equals(value))
                throw new IllegalArgumentException(entry.getKey() + " 只能是 false，提测不预演也不强制覆盖进行中的发布");
        }
    }

    private static void requireParameterName(Map<String, String> owners, String kind, String name) {
        if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_-]{0,63}"))
            throw new IllegalArgumentException("Jenkins 参数名称非法：" + kind);
        String previous = owners.putIfAbsent(name, kind);
        if (previous != null) throw new IllegalArgumentException("Jenkins " + previous + "与" + kind + "不能重名：" + name);
    }

    private void validateJob(Binding binding, AgentJenkinsClient.Target target, Map<String, String> selected) {
        if (selected.size() > 100) throw new IllegalArgumentException("Jenkins 参数数量超过上限");
        var job = jenkins.testJobDefinition(target);
        if (!binding.jobName().equals(job.path("fullName").asText()) || !job.path("buildable").asBoolean())
            throw new IllegalArgumentException("测试 Job 不可构建或身份不符");
        var names = new HashSet<String>(); JsonNode environmentDefinition = null;
        String environment = environmentParameter(binding);
        for (String section : List.of("actions", "property")) for (var property : job.path(section))
            for (var parameter : property.path("parameterDefinitions")) {
                String name = parameter.path("name").asText(); names.add(name);
                if (selected.containsKey(name) && !environment.equals(name)) {
                    var choices = parameter.path("choices");
                    if (choices.isArray() && !choices.isEmpty()) {
                        boolean matched = false;
                        for (var value : choices) if (selected.get(name).equals(value.asText())) matched = true;
                        if (!matched) throw new IllegalArgumentException("所选值不在 Jenkins 允许的选项中：" + name);
                    }
                }
                if (environment.equals(name)) {
                    // Jenkins 可能在 actions 和 property 重复返回同一参数，不能用后一组覆盖前一组生产选项。
                    if (environmentDefinition != null && !environmentDefinition.path("choices").equals(parameter.path("choices"))) {
                        throw new IllegalArgumentException("测试环境参数存在不一致的选项，未触发构建");
                    }
                    environmentDefinition = parameter;
                }
            }
        boolean targetConfirmed = false;
        if (environmentDefinition != null) {
            var choices = environmentDefinition.path("choices");
            if (choices.isArray() && !choices.isEmpty()) {
                // 两类任务都按环境参数的选项区分目标：容器任务是命名空间，旧环境任务是主机或别名。
                // 登记的目标须是其中一个选项；选项里混有生产目标时整个 Job 不用于提测。
                boolean mixed = false;
                for (var choice : choices) {
                    if (productionLike(choice.asText())) mixed = true;
                    if (binding.deployTarget().equals(choice.asText())) targetConfirmed = true;
                }
                if (mixed) targetConfirmed = false;
            }
        }
        var required = new HashSet<>(publicBranchParameters(binding).keySet());
        required.add(branchParameter(binding)); required.add(environment);
        required.addAll(fixedParameters(binding).keySet());
        if (isKubernetes(binding)) required.addAll(SAFETY_PARAMETERS);
        if (!targetConfirmed || !names.containsAll(required))
            throw new IllegalArgumentException("Job 参数或登记的测试目标无法核实，未触发构建");
    }

    private AgentJenkinsClient.Target target(Binding binding) {
        validateBinding(binding);
        var instance = policies.current().instances().stream().filter(i -> i.enabled() && i.id().equals(binding.instanceId()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("系统集成 Jenkins 实例未启用"));
        if (!URI.create(instance.baseUrl().replaceAll("/+$", "") + "/").equals(URI.create(binding.baseUrl())))
            throw new IllegalArgumentException("Jenkins 实例地址已变化，请重新核实测试目标");
        return new AgentJenkinsClient.Target(URI.create(instance.baseUrl()), List.of(binding.jobName()), instance.userName(),
                configs.requireSecretValue(instance.credentialGroup(), instance.tokenKey()));
    }

    private AgentGitLabClient.Target repository(Binding binding) {
        var line = lines.findByCode(binding.businessLineCode());
        if (line == null || !Boolean.TRUE.equals(line.getEnabled()) ||
                !Objects.equals(line.getGitlabGroupName()+"/"+binding.systemName(), binding.projectPath()))
            throw new IllegalArgumentException("测试绑定仓库与业务线不符");
        if (line.getSupportedEnvironments() != null && !line.getSupportedEnvironments().isBlank()
                && Arrays.stream(line.getSupportedEnvironments().split(","))
                .noneMatch(code -> code.trim().equalsIgnoreCase(binding.environmentCode().trim())))
            throw new IllegalArgumentException("目标业务线不支持所选测试环境");
        return resolveRepository(binding.projectPath());
    }

    private AgentGitLabClient.Target resolveRepository(String path) {
        var connection = settings.connection();
        return gitlab.resolve(URI.create(connection.webApiUrl()), path, connection.accessToken());
    }
    private IntakeRecordEntity requireIntake(Long id) {
        var intake = id == null ? null : intakes.findById(id);
        if (intake == null) throw new IllegalArgumentException("需求不存在");
        return intake;
    }
    private Set<String> systems(Long id) {
        var analysis = analyses.findLatestByIntakeId(id);
        if (analysis == null || analysis.getDraftJson() == null) return Set.of();
        var draft = json.readValue(analysis.getDraftJson(), DevelopmentAnalysisDraft.class);
        var result = new LinkedHashSet<String>();
        if (draft.workItems() != null) for (var item : draft.workItems()) if (item.systemTags() != null) result.addAll(item.systemTags());
        result.removeIf(tag -> tag == null || tag.isBlank());
        return result;
    }
    private List<Long> sourceIds(Long intakeId, Request request) {
        var ids = new TreeSet<Long>(); ids.add(intakeId);
        if (request.intakeIds() != null) {
            if (request.intakeIds().size() > 20 || request.intakeIds().stream().anyMatch(Objects::isNull)) throw new IllegalArgumentException("一次合测最多20个需求");
            ids.addAll(request.intakeIds());
        }
        if (ids.size() > 20) throw new IllegalArgumentException("一次合测最多20个需求");
        return List.copyOf(ids);
    }
    private Row requirePrevious(Long intakeId, String id) {
        var row = deployments.find(id);
        if (row == null || !Objects.equals(row.intakeId(), intakeId)) throw new IllegalArgumentException("原测试批次不属于此需求");
        return row;
    }
    static void requireDevelopmentBranch(String branch) {
        AgentCodePolicy.branch(branch);
        String normalized = branch.toLowerCase(Locale.ROOT);
        if (Set.of("master", "main", "prod", "production").contains(normalized)
                || normalized.startsWith("test/") || normalized.startsWith("prod/") || normalized.startsWith("production/"))
            throw new IllegalArgumentException("需求必须使用明确的开发分支，不能直接发布生产基线或测试分支");
    }
    private Plan plan(Row row) { return json.readValue(row.planJson(), Plan.class); }
    private View view(Row row) { return view(row, null); }
    private View view(Row row, ReleaseItem item) {
        return new View(row.id(), row.intakeId(), plan(row), row.status(), row.buildNumber(),
                row.buildUrl(), row.actualSha(), row.message(), row.requestedBy(), row.createdAt(), item);
    }
    private String safeMessage(RuntimeException ex) {
        return ex.getMessage() != null && (ex instanceof IllegalArgumentException || ex instanceof AgentGitLabClient.Failure || ex instanceof AgentJenkinsClient.ClientFailure)
                ? ex.getMessage().substring(0, Math.min(ex.getMessage().length(), 1800))
                : "测试发布处理失败，请核对配置与日志（" + ex.getClass().getSimpleName() + "）";
    }
}
