package cn.aslight.workhub.model.intake;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 测试发布记录；研发分支始终保留，合测分支随同一批次重复使用。 */
public final class IntakeTestDeployment {
    private IntakeTestDeployment() { }
    /** 旧环境任务：进程部署在主机上，参数名固定。 */
    public static final String PLATFORM_VM = "VM";
    /** 容器任务：一个 Job 以环境参数区分命名空间，参数名由绑定声明。 */
    public static final String PLATFORM_K8S = "K8S";
    public record Request(String bindingId, List<Long> intakeIds, String previousId) { }
    /** platform、jobParameters 为空即旧环境任务；历史计划 JSON 没有这两个字段，读出来也是旧环境任务。 */
    public record Binding(String id, String businessLineCode, String systemName, String projectPath,
                          String instanceId, String baseUrl, String jobName, String environmentCode,
                          String deployTarget, String serverAddress, String publicBranch, boolean enabled,
                          String platform, JobParameters jobParameters) {
        public Binding(String id, String businessLineCode, String systemName, String projectPath,
                       String instanceId, String baseUrl, String jobName, String environmentCode,
                       String deployTarget, String serverAddress, String publicBranch, boolean enabled) {
            this(id, businessLineCode, systemName, projectPath, instanceId, baseUrl, jobName, environmentCode,
                    deployTarget, serverAddress, publicBranch, enabled, null, null);
        }
        public boolean kubernetes() { return isKubernetes(this); }
    }
    /** 环境参数的取值恒为 deployTarget；其余参数缺省沿用旧环境任务的参数名。 */
    public record JobParameters(String branch, String environment,
                                Map<String, String> publicBranches, Map<String, String> fixed) {
        public JobParameters {
            if (publicBranches != null) publicBranches = Collections.unmodifiableMap(new LinkedHashMap<>(publicBranches));
            if (fixed != null) fixed = Collections.unmodifiableMap(new LinkedHashMap<>(fixed));
        }
    }
    public record Source(Long intakeId, String name, String branch, String sha) { }
    public record Plan(Binding binding, List<Source> sources, String branch, String baseSha,
                       String previousId, String expectedSha) { }
    public record Row(String id, Long intakeId, String activeKey, String planJson, String status,
                      Long queueId, Long buildNumber, String buildUrl, String actualSha, String message,
                      String requestedBy, java.time.LocalDateTime createdAt, java.time.LocalDateTime updatedAt) { }
    public record View(String id, Long intakeId, Plan plan, String status, Long buildNumber,
                       String buildUrl, String actualSha, String message, String requestedBy,
                       java.time.LocalDateTime createdAt) { }

    public static boolean isKubernetes(Binding binding) {
        return PLATFORM_K8S.equalsIgnoreCase(trimmed(binding.platform()));
    }

    public static String branchParameter(Binding binding) {
        return trimmed(binding.jobParameters() == null ? null : binding.jobParameters().branch(), "project_branch");
    }

    public static String environmentParameter(Binding binding) {
        return trimmed(binding.jobParameters() == null ? null : binding.jobParameters().environment(), "deploy_test_env");
    }

    /** 没有显式给出映射时，旧环境任务只有一个写死的公共依赖参数。 */
    public static Map<String, String> publicBranchParameters(Binding binding) {
        if (binding.jobParameters() != null && binding.jobParameters().publicBranches() != null) {
            return binding.jobParameters().publicBranches();
        }
        return Map.of("thctay_public_branch", binding.publicBranch());
    }

    public static Map<String, String> fixedParameters(Binding binding) {
        return binding.jobParameters() == null || binding.jobParameters().fixed() == null
                ? Map.of() : binding.jobParameters().fixed();
    }

    /** 没有声明的参数沿用旧环境任务的写死名字；容器任务不预演、不强制覆盖进行中的发布。 */
    public static Map<String, String> parameters(Plan plan) {
        Binding binding = plan.binding();
        if (binding.jobParameters() == null && !isKubernetes(binding)) {
            return Map.of("deploy_test_env", binding.deployTarget(), "project_branch", plan.branch(),
                    "thctay_public_branch", binding.publicBranch());
        }
        Map<String, String> result = new LinkedHashMap<>();
        if (isKubernetes(binding)) {
            result.put("CHECK_ONLY", "false");
            result.put("FORCE_DEPLOY", "false");
        }
        result.putAll(fixedParameters(binding));
        result.putAll(publicBranchParameters(binding));
        result.put(branchParameter(binding), plan.branch());
        result.put(environmentParameter(binding), binding.deployTarget());
        return Collections.unmodifiableMap(result);
    }

    private static String trimmed(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
    private static String trimmed(String value) { return value == null ? "" : value.trim(); }
}
