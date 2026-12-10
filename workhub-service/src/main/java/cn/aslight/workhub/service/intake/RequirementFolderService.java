package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.service.runtime.InstanceDirectories;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeRequirementFolderResponse;
import org.springframework.stereotype.Service;

import java.awt.Desktop;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/**
 * 需求本地文件夹服务。
 */
@Service
public class RequirementFolderService {
    private final InstanceDirectories directories;
    private final IntakeMapper intakeMapper;
    private final RequirementMaterialExportService materialExportService;
    private final DevelopmentPlanFolderService archiveFolders;

    public RequirementFolderService(IntakeMapper intakeMapper, RequirementMaterialExportService materialExportService,
                                    DevelopmentPlanFolderService archiveFolders, InstanceDirectories directories) {
        this.intakeMapper = intakeMapper;
        this.materialExportService = materialExportService;
        this.archiveFolders = archiveFolders;
        this.directories = directories;
    }

    public void scheduleMaterialExport(Long intakeId) {
        IntakeRecordEntity intake = intakeMapper.findById(intakeId);
        if (intake == null || isRecognitionIncomplete(intake)) {
            return;
        }
        materialExportService.scheduleAfterCommit(intakeId, () -> ensureFolder(intakeId));
    }

    public IntakeRequirementFolderResponse open(Long intakeId) {
        IntakeRecordEntity intake = intakeMapper.findById(intakeId);
        if (intake == null) {
            throw new IllegalArgumentException("需求不存在");
        }
        Path folderPath = archiveFolders.materialDirectory(directories.documents, intake);
        try {
            KnowledgeArchiveFiles.directory(directories.documents, folderPath);
            openPath(folderPath);
        } catch (IOException ex) {
            throw new IllegalStateException("打开需求文件夹失败：" + folderPath, ex);
        }
        return new IntakeRequirementFolderResponse(
                intakeId,
                folderPath.getParent().toString(),
                folderPath.getFileName().toString(),
                folderPath.toString(),
                true
        );
    }

    /** 同一服务内串行分配目录，避免名称相同的不同需求竞争认领。 */
    synchronized Path ensureFolder(Long intakeId) {
        IntakeRecordEntity intake = intakeMapper.findById(intakeId);
        if (intake == null) {
            throw new IllegalArgumentException("需求不存在");
        }
        if (isRecognitionIncomplete(intake)) {
            throw new IllegalStateException("需求识别尚未成功，暂不自动导出需求材料");
        }
        Path folder = archiveFolders.materialDirectory(directories.documents, intake);
        try {
            KnowledgeArchiveFiles.directory(directories.documents, folder.getParent());
            return KnowledgeArchiveFiles.locked(folder.getParent(), () -> {
                KnowledgeArchiveFiles.directory(directories.documents, folder);
                Path marker = KnowledgeArchiveFiles.checked(directories.documents, folder.resolve(".workhub-intake-id"));
                if (Files.exists(marker)) {
                    if (!Long.toString(intakeId).equals(Files.readString(marker).trim())) {
                        throw new IOException("材料目录已属于其他需求：" + folder);
                    }
                } else {
                    Files.writeString(marker, Long.toString(intakeId), StandardOpenOption.CREATE_NEW);
                }
                return folder;
            });
        } catch (IOException ex) {
            throw new IllegalStateException("创建需求材料目录失败：" + folder, ex);
        }
    }

    private boolean isRecognitionIncomplete(IntakeRecordEntity intake) {
        String status = intake.getEnrichmentStatus();
        return IntakeEnrichmentStatus.PENDING.equals(status)
                || IntakeEnrichmentStatus.RUNNING.equals(status)
                || IntakeEnrichmentStatus.FAILED.equals(status)
                || IntakeEnrichmentStatus.UNVERIFIED.equals(status);
    }

    void openPath(Path path) throws IOException {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
            Desktop.getDesktop().open(path.toFile());
            return;
        }
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (osName.contains("mac")) {
            new ProcessBuilder("open", path.toString()).start();
            return;
        }
        if (osName.contains("win")) {
            new ProcessBuilder("explorer", path.toString()).start();
            return;
        }
        new ProcessBuilder("xdg-open", path.toString()).start();
    }

}
