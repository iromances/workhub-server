package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.service.runtime.InstanceDirectories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RequirementFolderServiceTest {
    @TempDir Path root;
    private final IntakeMapper mapper = mock(IntakeMapper.class);
    private final RequirementMaterialExportService exporter = mock(RequirementMaterialExportService.class);
    private final DevelopmentPlanFolderService archive = mock(DevelopmentPlanFolderService.class);
    private RequirementFolderService folders;
    private Path target;
    private final IntakeRecordEntity intake = new IntakeRecordEntity();

    @BeforeEach void setup() {
        var directories = new InstanceDirectories("repos", "standards", root.toString(), "", "engineering/agents-playbook", "");
        folders = spy(new RequirementFolderService(mapper, exporter, archive, directories));
        target = root.resolve("BL000001-示例/需求/SP-1-名称/原始材料");
        intake.setId(1L);
        when(mapper.findById(1L)).thenReturn(intake);
        when(archive.materialDirectory(root, intake)).thenReturn(target);
    }

    @Test void archiveIsReusedAndOnlyRequestedOpensDesktop() throws Exception {
        assertEquals(target, folders.ensureFolder(1L));
        Files.writeString(target.resolve("笔记.md"), "用户材料");
        assertEquals(target, folders.ensureFolder(1L));
        assertEquals("用户材料", Files.readString(target.resolve("笔记.md")));
        verify(folders, never()).openPath(any());
        doNothing().when(folders).openPath(target);
        assertEquals(target.toString(), folders.open(1L).folderPath());
        verify(folders).openPath(target);
    }

    @Test void rejectsConflictingOwnersAndSymlinks() throws Exception {
        Files.createDirectories(target);
        Files.writeString(target.resolve(".workhub-intake-id"), "2");
        assertThrows(IllegalStateException.class, () -> folders.ensureFolder(1L));
        Path link = Files.createSymbolicLink(root.resolve("链接"), target);
        when(archive.materialDirectory(root, intake)).thenReturn(link.resolve("需求/原始材料"));
        assertThrows(IllegalStateException.class, () -> folders.ensureFolder(1L));
    }

    @Test void legacyMaterialsKeepUserFilesAndRepeatSafely(@TempDir Path old) throws Exception {
        var config = mock(cn.aslight.workhub.service.system.SysConfigService.class);
        var directories = new InstanceDirectories("repos", "standards", root.toString(), old.toString(), "engineering/agents-playbook", "");
        Path original = Files.createDirectory(old.resolve("旧名称"));
        Files.writeString(original.resolve(".workhub-intake-id"), "1");
        Files.writeString(original.resolve("用户笔记.md"), "手工记录");
        var migration = new LegacyCacheDirectories(directories, config, mapper, archive);
        migration.run(null);
        assertEquals("手工记录", Files.readString(target.resolve("用户笔记.md")));
        Files.writeString(target.resolve("用户笔记.md"), "已经修订");
        migration.run(null);
        assertEquals("已经修订", Files.readString(target.resolve("用户笔记.md")));
        assertEquals("手工记录", Files.readString(original.resolve("用户笔记.md")));
    }

    @Test void onlySuccessfullyRecognizedRecordsScheduleExport() {
        for (String state : java.util.List.of("PENDING", "RUNNING", "FAILED", "UNVERIFIED")) {
            intake.setEnrichmentStatus(state);
            folders.scheduleMaterialExport(1L);
            assertThrows(IllegalStateException.class, () -> folders.ensureFolder(1L));
        }
        assertFalse(Files.exists(target));
        assertThrows(IllegalArgumentException.class, () -> folders.ensureFolder(99L));
        verifyNoInteractions(exporter);
        intake.setEnrichmentStatus("SUCCEEDED");
        folders.scheduleMaterialExport(1L);
        verify(exporter).scheduleAfterCommit(eq(1L), any());
    }
}
