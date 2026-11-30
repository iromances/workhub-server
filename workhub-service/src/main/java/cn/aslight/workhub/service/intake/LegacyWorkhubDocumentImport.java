package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.service.runtime.InstanceDirectories;
import cn.aslight.workhub.service.system.SysConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;

/** 导入旧版自动归档布局；手工维护的 REQ 规格目录与其他业务线保持原归属。 */
@Component
public class LegacyWorkhubDocumentImport implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(LegacyWorkhubDocumentImport.class);
    private static final Set<String> GENERATED = Set.of("source.md", "manifest.json", "研发评估.md",
            "proposal.md", "design.md", "tasks.md");
    private final SysConfigService config;
    private final WorkhubDocumentStore store;
    private final InstanceDirectories directories;

    public LegacyWorkhubDocumentImport(SysConfigService config, WorkhubDocumentStore store, InstanceDirectories directories) {
        this.config = config;
        this.store = store;
        this.directories = directories;
    }

    @Override public void run(ApplicationArguments args) throws IOException {
        store.migrateLegacyPaths();
        Path oldDocs;
        try {
            oldDocs = RepositoryDocumentPaths.resolve(config, directories.repositories);
        } catch (IllegalStateException ex) {
            LOG.info("本实例未定位到历史归档：{}", ex.getMessage());
            return;
        }
        importFrom(oldDocs);
    }

    void importFrom(Path oldDocs) throws IOException {
        Path businessLines = KnowledgeArchiveFiles.checked(oldDocs, oldDocs.resolve("业务线"));
        if (!Files.isDirectory(businessLines)) return;
        Path targetDocs = directories.documents;
        if (targetDocs.startsWith(oldDocs) || oldDocs.startsWith(targetDocs)) {
            throw new IllegalStateException("历史归档目录与文档缓存重叠");
        }
        try (var lines = Files.list(businessLines)) {
            for (Path line : lines.filter(p -> p.getFileName().toString().startsWith("BL000012-")).toList()) {
                Path iterations = KnowledgeArchiveFiles.checked(oldDocs, line.resolve("需求迭代"));
                if (!Files.isDirectory(iterations)) continue;
                try (var files = Files.walk(iterations)) {
                    for (var iterator = files.iterator(); iterator.hasNext();) {
                        Path source = iterator.next();
                        Path relative = iterations.relativize(source);
                        if (relative.getNameCount() < 4 || !relative.getName(1).toString().matches("[0-9]{4}")
                                || !GENERATED.contains(source.getFileName().toString())
                                || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) continue;
                        store.update(() -> {
                            Path target = store.legacyTarget(line.relativize(source));
                            byte[] bytes = Files.readAllBytes(KnowledgeArchiveFiles.checked(oldDocs, source));
                            byte[] current = store.body(target);
                            if (current == null) {
                                store.save(target, bytes);
                                if (!Arrays.equals(bytes, store.body(target))) throw new IOException("历史文档导入校验失败：" + source);
                            }
                            if (relative.getNameCount() == 4 && source.endsWith("研发评估.md")) store.indexReport(target);
                            return null;
                        });
                    }
                }
            }
        }
    }
}
