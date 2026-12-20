package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.mcp.runtime.WorkhubPaths;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.intake.GitlabRepositoryService;
import cn.aslight.workhub.service.intake.GitlabSnapshotService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 员工只读入口。只接收仓库标识和相对路径，实际分支、凭据、物理目录均由服务端选择。 */
@Service
public class McpRepositoryReader {
    static final String CONTEXT_REQUIRED = "CONTEXT_REQUIRED 请提供 businessLineCode、environmentCode、projectPath 和仓库内相对 path。"
            + "可通过 get_business_line_context 设置 includeRepositories=true 获取仓库路径。";
    private final BusinessLineMapper lines;
    private final RepositoryBranchResolver branches;
    private final GitlabSnapshotService snapshots;
    private final RepositoryFileService files;
    private final GitlabRepositoryService repositories;

    public McpRepositoryReader(BusinessLineMapper lines, RepositoryBranchResolver branches,
                               GitlabSnapshotService snapshots, RepositoryFileService files,
                               GitlabRepositoryService repositories) {
        this.lines = lines;
        this.branches = branches;
        this.snapshots = snapshots;
        this.files = files;
        this.repositories = repositories;
    }

    /** 只有显式请求仓库发现才访问 GitLab，普通上下文查询无需依赖 GitLab。 */
    List<String> projectPaths(String code) {
        List<BusinessLineEntity> all = lines.findAll(null);
        var line = activeLine(all, code);
        try {
            return repositories.listGroupProjectSystems(code).stream()
                    .map(GitlabRepositoryService.GitlabProjectSystem::pathWithNamespace)
                    .filter(path -> belongsTo(all, line, path))
                    .filter(files::allowsProject).distinct().sorted().toList();
        } catch (RuntimeException ex) {
            throw new IllegalStateException("REMOTE_UNAVAILABLE 无法核实 GitLab 仓库清单，请检查系统集成。", ex);
        }
    }

    @FunctionalInterface
    interface Read {
        Map<String, Object> apply(RepositoryFileService view) throws IOException;
    }

    /** 仅保留平台返回的业务线文档目录。与代码同处仓库根的协作资料不能放开其父目录。 */
    static String documentLine(McpResourceCatalog catalog, JsonNode args) {
        if (catalog == null || args == null || args.has("projectPath") || !args.path("path").isTextual()) return null;
        Path path;
        try {
            path = Path.of(args.path("path").asText()).normalize();
        } catch (java.nio.file.InvalidPathException invalidPath) {
            throw new IllegalArgumentException(CONTEXT_REQUIRED);
        }
        if (!path.isAbsolute()) return null;
        for (var line : catalog.businessLines()) {
            if (!line.enabled()) continue;
            Path archive = WorkhubPaths.businessLineArchive(catalog.knowledge(), line.code(), line.name());
            if (archive != null && path.startsWith(archive.normalize())) return line.code();
        }
        return null;
    }

    Map<String, Object> read(McpResourceCatalog catalog, JsonNode args, Read operation) throws IOException {
        String path = required(args, "path");
        if (!args.has("projectPath") && (files.isStandardsPath(path) || documentLine(catalog, args) != null)) {
            return operation.apply(files);
        }
        String code = required(args, "businessLineCode").toUpperCase(Locale.ROOT);
        String env = required(args, "environmentCode").toUpperCase(Locale.ROOT);
        String project = required(args, "projectPath");
        RepositoryFileService.validateRelativePath(path);
        String expected = optional(args, "expectedSha");
        if (expected != null && !expected.matches("[0-9a-f]{40}([0-9a-f]{24})?")) {
            throw new IllegalArgumentException("expectedSha 必须为完整提交 SHA");
        }
        String binding = optional(args, "bindingId");
        Long intakeId = null;
        if (args.hasNonNull("intakeId")) {
            try {
                intakeId = Long.valueOf(args.path("intakeId").asText());
                if (intakeId < 1) throw new NumberFormatException();
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("intakeId 必须是正整数");
            }
        }
        List<BusinessLineEntity> all = lines.findAll(null);
        BusinessLineEntity line = activeLine(all, code);
        if (!belongsTo(all, line, project) || !files.allowsProject(project)) throw denied();
        boolean production = isProduction(catalog, line, env);
        RepositoryBranchResolver.Selection selection;
        try {
            selection = branches.resolve(code, env, production, project, intakeId, binding);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("BRANCH_UNRESOLVED " + ex.getMessage(), ex);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("BRANCH_UNRESOLVED 请核对分支策略和发布记录。", ex);
        }
        try {
            return snapshots.withSnapshot(project, selection.branch(), production, snapshot -> {
                if (expected != null && !expected.equals(snapshot.commitSha())) {
                    throw new IllegalStateException("REVISION_CHANGED 当前提交为 " + snapshot.commitSha()
                            + "，请使用新提交重新读取本仓库相关证据。");
                }
                var result = new LinkedHashMap<>(operation.apply(files.snapshotView(snapshot.root())));
                result.put("revision", new Revision(project, selection.branch(), selection.source(),
                        snapshot.commitSha(), snapshot.checkedAt().toString(), snapshot.syncedAt().toString(),
                        snapshot.syncAction(), selection.deploymentSha(),
                        selection.deploymentSha() == null ? null : selection.deploymentSha().equals(snapshot.commitSha())));
                return result;
            });
        } catch (GitlabSnapshotService.SnapshotException ex) {
            throw new IllegalStateException(ex.code() + " " + ex.getMessage(), ex);
        }
    }

    record Revision(String projectPath, String branch, String branchSource, String commitSha,
                    String checkedAt, String syncedAt, String syncAction, String deploymentSha, Boolean matchesDeployment) {}

    /** REQ-a365eca5：某业务线在某环境是否按生产分支读取，判定规则与仓库读取相同，供排查上下文复用。 */
    boolean productionRead(McpResourceCatalog catalog, String businessLineCode, String environmentCode) {
        return isProduction(catalog, activeLine(lines.findAll(null), businessLineCode), environmentCode);
    }

    /** REQ-a365eca5：业务线配置的支持环境，没有配置时为空。排查上下文用它把“这个环境不能读代码”的原因说清楚。 */
    java.util.Optional<String> supportedEnvironments(String businessLineCode) {
        try {
            return lines.findAll(null).stream()
                    .filter(line -> businessLineCode.equalsIgnoreCase(line.getBusinessLineCode()))
                    .map(BusinessLineEntity::getSupportedEnvironments)
                    .filter(value -> value != null && !value.isBlank())
                    .findFirst();
        } catch (RuntimeException ex) {
            return java.util.Optional.empty();
        }
    }

    static boolean isProduction(McpResourceCatalog catalog, BusinessLineEntity line, String env) {
        var environments = catalog.environments().stream().filter(item -> env.equalsIgnoreCase(item.code())).toList();
        if (environments.stream().anyMatch(item -> !item.enabled())) throw denied();
        String supported = line.getSupportedEnvironments();
        if (supported == null || supported.isBlank()) {
            if (environments.isEmpty()) throw denied();
        } else if (Arrays.stream(supported.split(",")).noneMatch(code -> env.equalsIgnoreCase(code.trim()))) {
            throw denied();
        }
        return Set.of("PROD", "PRODUCTION").contains(env)
                || environments.stream().anyMatch(McpResourceCatalog.Environment::production);
    }

    private static BusinessLineEntity activeLine(List<BusinessLineEntity> lines, String code) {
        return lines.stream().filter(line -> code.equalsIgnoreCase(line.getBusinessLineCode())
                && Boolean.TRUE.equals(line.getEnabled()) && line.getGitlabGroupName() != null
                && !line.getGitlabGroupName().isBlank()).findFirst().orElseThrow(McpRepositoryReader::denied);
    }

    /** 同时登记父组和子组时，父组权限不覆盖归属其他业务线的子组。 */
    private static boolean belongsTo(List<BusinessLineEntity> lines, BusinessLineEntity line, String project) {
        String group = normalizedGroup(line.getGitlabGroupName());
        if (project == null || group.isEmpty()) return false;
        String canonical = project.toLowerCase(Locale.ROOT);
        return canonical.startsWith(group + "/") && lines.stream()
                .map(BusinessLineEntity::getGitlabGroupName).filter(java.util.Objects::nonNull)
                .map(McpRepositoryReader::normalizedGroup)
                .noneMatch(other -> other.length() > group.length() && canonical.startsWith(other + "/"));
    }

    private static String normalizedGroup(String group) {
        return group.trim().replaceAll("/+$", "").toLowerCase(Locale.ROOT);
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("仓库或环境不存在或无权访问");
    }

    private static String required(JsonNode args, String field) {
        String value = optional(args, field);
        if (value == null) throw new IllegalArgumentException(CONTEXT_REQUIRED);
        return value;
    }

    private static String optional(JsonNode args, String field) {
        if (!args.hasNonNull(field)) return null;
        String value = args.path(field).textValue();
        if (value == null || value.isBlank() || !value.equals(value.trim())) {
            throw new IllegalArgumentException("请核对仓库参数 " + field);
        }
        return value;
    }
}
