package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.*;
import cn.aslight.workhub.service.agent.AgentCodePolicy;
import cn.aslight.workhub.service.agent.AgentGitLabClient;
import cn.aslight.workhub.service.agent.AgentGitLabClient.Target;

import java.util.*;
import java.util.function.Function;

import static cn.aslight.workhub.model.intake.IntakeTestDeployment.*;
import static cn.aslight.workhub.service.intake.IntakeTestDeploymentService.requireDevelopmentBranch;

/** 提测时只读冻结分支。持久化后才允许调度器创建快照或执行测试合并。 */
final class IntakeReleaseBranches {
    private final AgentGitLabClient gitlab;
    private final Function<String, Target> publicRepository;

    IntakeReleaseBranches(AgentGitLabClient gitlab, Function<String, Target> publicRepository) {
        this.gitlab = gitlab;
        this.publicRepository = publicRepository;
    }

    Plan freeze(String id, Target repo, Binding binding, Request request, IntakeRecordEntity primary,
                List<IntakeRecordEntity> intakes, Plan previous) {
        var old = previous == null ? null : previous.choice();
        var publicBranches = new LinkedHashMap<>(publicBranchParameters(binding));
        if (old != null) publicBranches.putAll(old.publicBranches());
        if (request.publicBranches() != null) {
            if (!publicBranches.keySet().containsAll(request.publicBranches().keySet()))
                throw new IllegalArgumentException("public 参数未在该测试目标登记");
            publicBranches.putAll(request.publicBranches());
        }
        publicBranches.values().forEach(AgentCodePolicy::branch);
        String development = primary.getDevelopmentBranchName();
        String source = nonblank(request.sourceBranch(), old == null ? development : old.sourceBranch());
        String merge = nonblank(request.mergeBranch(), old == null ? null : old.mergeBranch());
        requireDevelopmentBranch(source);
        if (merge != null) AgentGitLabClient.requireExistingTestName(merge);
        if (request.retryOriginal()) {
            if (!hasFrozenVersions(previous) || !old.sourceBranch().equals(source) || !Objects.equals(old.mergeBranch(), merge)
                    || !old.publicBranches().equals(publicBranches))
                throw new IllegalArgumentException("原业务或 public 版本无法锁定或参数已变化，请按最新修复补发");
            var branch = generated(id);
            verifyNewTarget(repo, branch);
            for (var path : publicRepositories(binding).values()) verifyNewTarget(publicRepository.apply(path), branch);
            var choice = new Choice(primary.getBusinessLineCode(), development, source, merge,
                    old.publicBranches(), old.publicShas(), true);
            return new Plan(binding, previous.sources(), branch, previous.expectedSha(), request.previousId(),
                    previous.expectedSha(), choice);
        }

        var sources = new ArrayList<Source>();
        for (var intake : intakes) {
            var name = intake.getId().equals(primary.getId()) ? source : intake.getDevelopmentBranchName();
            var branch = gitlab.branch(repo, name);
            if (branch == null || branch.defaultBranch()) throw new IllegalArgumentException("远程研发分支不存在或为默认分支：" + name);
            sources.add(new Source(intake.getId(), intake.getRequirementName(), name, branch.sha()));
        }
        var publicShas = new LinkedHashMap<String, String>();
        publicRepositories(binding).forEach((key, path) -> {
            var branch = gitlab.branch(publicRepository.apply(path), publicBranches.get(key));
            if (branch == null) throw new IllegalArgumentException("未找到已映射的 public 分支：" + key);
            publicShas.put(key, branch.sha());
        });
        String branch = source;
        String base = null;
        String expected = sources.getFirst().sha();
        if (merge != null) {
            branch = merge;
            base = existingTarget(repo, merge).sha();
            expected = null;
        } else if (sources.size() > 1) {
            expected = null;
            if (previous != null && (old == null || !old.retryOriginal())) {
                branch = previous.branch();
                AgentGitLabClient.requireTestBranch(branch);
                base = existingTarget(repo, branch).sha();
            } else {
                var master = gitlab.branch(repo, "master");
                if (master == null) throw new IllegalArgumentException("缺少生产基线 master，未新建测试分支");
                branch = generated(id);
                base = master.sha();
                verifyNewTarget(repo, branch);
            }
        }
        var choice = new Choice(primary.getBusinessLineCode(), development, source, merge, Map.copyOf(publicBranches),
                Map.copyOf(publicShas), false);
        return new Plan(binding, List.copyOf(sources), branch, base, request.previousId(), expected, choice);
    }

    static boolean hasFrozenVersions(Plan plan) {
        if (plan == null || plan.choice() == null || !fullSha(plan.expectedSha())) return false;
        var keys = publicBranchParameters(plan.binding()).keySet();
        return keys.equals(publicRepositories(plan.binding()).keySet()) && keys.equals(plan.choice().publicShas().keySet())
                && plan.choice().publicShas().values().stream().allMatch(IntakeReleaseBranches::fullSha);
    }

    private static boolean fullSha(String value) {
        return value != null && value.matches("[a-f0-9]{40}([a-f0-9]{24})?");
    }

    private static String nonblank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String generated(String id) { return "test/workhub-" + id.replace("-", ""); }

    private void verifyNewTarget(Target repository, String branch) {
        AgentGitLabClient.requireTestBranch(branch);
        gitlab.requireUnprotected(repository, branch);
        if (gitlab.branch(repository, branch) != null) throw new IllegalArgumentException("新测试分支已存在，未覆盖");
    }

    private AgentGitLabClient.Branch existingTarget(Target repo, String name) {
        gitlab.requireUnprotected(repo, name);
        var current = gitlab.branch(repo, name);
        if (current == null || current.defaultBranch() || current.protectedBranch())
            throw new IllegalArgumentException("测试目标不存在、为默认分支或受保护，未合并");
        return current;
    }

    /** 原版重试不读取已移动的研发分支，也不向原合测分支再次合并。 */
    Plan prepare(String id, Target repo, Plan plan) {
        var choice = plan.choice();
        if (choice != null && choice.retryOriginal()) {
            if (!generated(id).equals(plan.branch()) || !hasFrozenVersions(plan))
                throw new IllegalArgumentException("原版重试快照无效");
            gitlab.createTestBranch(repo, plan.branch(), plan.expectedSha());
            publicRepositories(plan.binding()).forEach((key, path) ->
                    gitlab.createTestBranch(publicRepository.apply(path), plan.branch(), choice.publicShas().get(key)));
            if (!plan.expectedSha().equals(existingTarget(repo, plan.branch()).sha()))
                throw new IllegalArgumentException("业务快照与原提交不一致，未发布");
            requirePublicVersions(plan);
            return plan;
        }
        for (var source : plan.sources()) {
            var current = gitlab.branch(repo, source.branch());
            if (current == null || current.defaultBranch() || !source.sha().equals(current.sha()))
                throw new IllegalArgumentException("研发分支已变化，请重新提交测试发布");
        }
        requirePublicVersions(plan);
        boolean specified = choice != null && choice.mergeBranch() != null;
        if (!specified && plan.sources().size() == 1) return plan;
        if (specified) AgentGitLabClient.requireExistingTestName(plan.branch());
        else AgentGitLabClient.requireTestBranch(plan.branch());
        if (!specified && generated(id).equals(plan.branch())) {
            verifyNewTarget(repo, plan.branch());
            gitlab.createTestBranch(repo, plan.branch(), plan.baseSha());
        } else {
            var target = existingTarget(repo, plan.branch());
            if (choice != null && !target.sha().equals(plan.baseSha()))
                throw new IllegalArgumentException("测试合并目标已变化，请核对后重新提交");
        }
        for (var source : plan.sources()) {
            if (specified) gitlab.mergeIntoExistingTestBranch(repo, source.branch(), plan.branch(), source.sha());
            else gitlab.mergeIntoTestBranch(repo, source.branch(), plan.branch(), source.sha());
        }
        return new Plan(plan.binding(), plan.sources(), plan.branch(), plan.baseSha(), plan.previousId(),
                existingTarget(repo, plan.branch()).sha(), choice);
    }

    void requirePublicVersions(Plan plan) {
        if (plan.choice() == null) return;
        publicRepositories(plan.binding()).forEach((key, path) -> {
            String name = publicBranch(plan, key, null);
            var branch = gitlab.branch(publicRepository.apply(path), name);
            if (branch == null || !branch.sha().equals(plan.choice().publicShas().get(key)))
                throw new IllegalArgumentException("public 分支与预期提交不符，请重新核对：" + key);
        });
    }
}
