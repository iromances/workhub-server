package cn.aslight.workhub.service.runtime;

import cn.aslight.workhub.mcp.runtime.WorkhubPaths;
import cn.aslight.workhub.service.system.SysConfigService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;

/** 相对目录均基于工程或 JAR 的实际位置；已有实例的持久化配置继续生效。 */
@Component
public class InstanceDirectories {
    public final Path repositories;
    public final Path standards;
    public final Path documents;
    private final Path materials;
    public final String playbookProject;
    private final String playbookPath;

    public InstanceDirectories(
            @Value("${workhub.paths.repositories:workhub-cache/repos}") String repositories,
            @Value("${workhub.paths.standards:${WORKHUB_STANDARDS_ROOT:config/standards}}") String standards,
            @Value("${workhub.paths.documents:workhub-cache/docs}") String documents,
            @Value("${workhub.paths.materials:${WORKHUB_MATERIALS_ROOT:}}") String materials,
            @Value("${workhub.paths.playbook-project:engineering/agents-playbook}") String playbookProject,
            @Value("${workhub.paths.playbook-path:}") String playbookPath) {
        this.repositories = resolve(repositories);
        this.standards = resolve(standards);
        this.documents = resolve(documents);
        this.materials = resolve(materials.isBlank() ? "data/进行中的需求" : materials);
        this.playbookProject = playbookProject;
        this.playbookPath = playbookPath;
    }

    public static InstanceDirectories defaults() {
        var environment = System.getenv();
        return new InstanceDirectories(environment.getOrDefault("WORKHUB_REPOSITORIES_ROOT", "workhub-cache/repos"),
                environment.getOrDefault("WORKHUB_STANDARDS_ROOT", "config/standards"),
                environment.getOrDefault("WORKHUB_DOCS_ROOT", "workhub-cache/docs"),
                environment.getOrDefault("WORKHUB_MATERIALS_ROOT", ""),
                WorkhubPaths.PLAYBOOK_PROJECT, environment.getOrDefault("WORKHUB_PLAYBOOK_PATH", ""));
    }

    public Path legacyMaterials(SysConfigService config) {
        String value = config.findPlainValue("intake.requirementFolder", "basePath");
        if (value == null || value.isBlank() || value.equals("/Users/aslight/Desktop/进行中的需求") && !Files.isDirectory(Path.of(value))) return materials;
        if (value.startsWith("~/")) return Path.of(System.getProperty("user.home")).resolve(value.substring(2)).normalize();
        return Path.of(value).toAbsolutePath().normalize();
    }

    public String explicitPlaybook(SysConfigService config) {
        return playbookPath.isBlank() ? config.findPlainValue("knowledge.project", "playbookPath") : resolve(playbookPath).toString();
    }

    public Path playbook(SysConfigService config) {
        String explicit = explicitPlaybook(config);
        return explicit == null || explicit.isBlank() ? WorkhubPaths.namespace(repositories, playbookProject)
                : Path.of(explicit).toAbsolutePath().normalize();
    }

    private static Path resolve(String value) {
        if (value.isBlank()) throw new IllegalArgumentException("目录配置不能为空");
        return WorkhubPaths.applicationHome().resolve(value).normalize();
    }
}
