package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.mcp.runtime.WorkhubPaths;
import cn.aslight.workhub.service.runtime.InstanceDirectories;
import cn.aslight.workhub.service.system.SysConfigService;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** 默认仓库根整体迁移以保留本地修改；旧材料按需求归属复制，保留原件。 */
@Component
@Order(0)
public class LegacyCacheDirectories implements ApplicationRunner {
    private final InstanceDirectories directories;
    private final SysConfigService config;
    private final IntakeMapper intakeMapper;
    private final DevelopmentPlanFolderService folders;

    public LegacyCacheDirectories(InstanceDirectories directories, SysConfigService config,
                                  IntakeMapper intakeMapper, DevelopmentPlanFolderService folders) {
        this.directories = directories;
        this.config = config;
        this.intakeMapper = intakeMapper;
        this.folders = folders;
    }

    @Override public void run(ApplicationArguments args) throws IOException {
        Path home = WorkhubPaths.applicationHome();
        Path oldRepos = home.resolve("cache/repos");
        if (directories.repositories.equals(home.resolve("workhub-cache/repos")) && Files.isDirectory(oldRepos, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(directories.repositories.getParent());
            if (Files.exists(directories.repositories)) throw new IOException("新旧 GitLab 仓库根同时存在，请先合并：" + oldRepos);
            Files.move(oldRepos, directories.repositories);
        }
        Path old = directories.legacyMaterials(config);
        if (old.startsWith(directories.documents) || directories.documents.startsWith(old) || !Files.isDirectory(old)) return;
        try (var children = Files.list(old)) {
            for (var folder : children.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                Path marker = KnowledgeArchiveFiles.checked(old, folder.resolve(".workhub-intake-id"));
                if (!Files.isRegularFile(marker) || Files.size(marker) > 32) continue;
                String owner = Files.readString(marker).trim();
                if (!owner.matches("[0-9]{1,18}")) continue;
                var intake = intakeMapper.findById(Long.parseLong(owner));
                if (intake == null) continue;
                Path target = folders.materialDirectory(directories.documents, intake);
                KnowledgeArchiveFiles.directory(directories.documents, target);
                KnowledgeArchiveFiles.locked(target.getParent(), () -> {
                    copyMaterials(folder, target);
                    return null;
                });
            }
        }
    }

    private void copyMaterials(Path source, Path target) throws IOException {
        Path receipt = KnowledgeArchiveFiles.checked(directories.documents, target.resolve(".workhub-imported-materials"));
        if (Files.exists(receipt)) return;
        try (var entries = Files.walk(source)) {
            for (var iterator = entries.iterator(); iterator.hasNext();) {
                Path entry = KnowledgeArchiveFiles.checked(source, iterator.next());
                if (Files.isDirectory(entry)) continue;
                if (!Files.isRegularFile(entry)) throw new IOException("旧材料不是普通文件：" + entry);
                Path to = KnowledgeArchiveFiles.checked(directories.documents, target.resolve(source.relativize(entry)));
                if (Files.exists(to)) {
                    if (Files.mismatch(entry, to) != -1) throw new IOException("需求材料迁移冲突：" + to);
                } else {
                    KnowledgeArchiveFiles.atomicWrite(directories.documents, to, Files.readAllBytes(entry));
                }
            }
        }
        Files.createFile(receipt);
        LoggerFactory.getLogger(getClass()).info("已迁移旧需求材料：{}", target);
    }
}
