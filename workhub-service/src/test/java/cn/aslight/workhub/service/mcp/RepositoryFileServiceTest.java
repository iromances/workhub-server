package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.service.runtime.InstanceDirectories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RepositoryFileServiceTest {

    @TempDir
    Path root;

    private RepositoryFileService serviceWithRoot() {
        return new RepositoryFileService(root.toString());
    }

    @Test
    void blankRootsDisableWholeService() {
        assertFalse(new RepositoryFileService("").enabled());
        assertFalse(new RepositoryFileService(null).enabled());
        assertTrue(serviceWithRoot().enabled());
    }

    @Test
    void listReadAndSearchInsideWhitelistedRoot() throws Exception {
        RepositoryFileService service = serviceWithRoot();
        Path module = root.resolve("biz-module");
        Files.createDirectories(module.resolve("src/main"));
        Files.writeString(module.resolve("src/main/App.java"), "class App {}\n");
        Files.writeString(module.resolve("README.md"), "一行说明\n需求关键词在此\n");

        Map<String, Object> listed = service.list(module.toString(), null, null);
        assertEquals(4, ((List<?>) listed.get("entries")).size()); // src、src/main、App.java、README.md

        Map<String, Object> read = service.readTextFile(module.resolve("README.md").toString(), null);
        assertTrue(((String) read.get("content")).contains("需求关键词"));

        Map<String, Object> searched = service.searchText(module.toString(), "需求关键词", null);
        assertEquals(1, ((List<?>) searched.get("matches")).size());
    }

    @Test
    void outsideRootAndRootItselfAreRejected() {
        RepositoryFileService service = serviceWithRoot();
        assertThrows(IllegalArgumentException.class, () -> service.readTextFile("/etc/passwd", null));
        assertThrows(IllegalArgumentException.class, () -> service.list(root.toString(), null, null));
        assertThrows(IllegalArgumentException.class, () -> service.searchText(root.resolve("../outside").normalize().toString(), "x", null));
    }

    @Test
    void symlinksAndBinaryAndOversizedContentAreRejected() throws Exception {
        RepositoryFileService service = serviceWithRoot();
        Path inner = root.resolve("inner");
        Files.createDirectories(inner);
        Path target = inner.resolve("target.txt");
        Files.writeString(target, "text");
        link(inner.resolve("link.txt"), target);

        assertThrows(Exception.class, () -> service.readTextFile(inner.resolve("link.txt").toString(), null));

        Path binary = inner.resolve("blob.bin");
        Files.write(binary, new byte[]{1, 0, 2, 3});
        assertThrows(IllegalArgumentException.class, () -> service.readTextFile(binary.toString(), null));

        Path big = inner.resolve("big.txt");
        Files.writeString(big, "x".repeat(2048));
        assertThrows(IllegalArgumentException.class, () -> service.readTextFile(big.toString(), 1024));
    }

    @Test
    void standardsCannotReachRepositoriesFromTheirParentButSiblingDocumentsRemainReadable() throws Exception {
        Path standards = Files.createDirectories(root.resolve("standards"));
        Path repositories = standards.resolve("nested/repos");
        var files = configured(root, repositories, standards);
        Path guide = Files.writeString(standards.resolve("guide.md"), "规范");
        assertTrue(files.isStandardsPath(guide.toString()), "首次检出前可读独立规范");
        Path source = Files.writeString(Files.createDirectories(repositories).resolve("App.java"), "source");
        assertFalse(files.isStandardsPath(standards.toString()));
        assertFalse(files.isStandardsPath(repositories.getParent().toString()));
        assertFalse(files.isStandardsPath(source.toString()));
        assertTrue(files.isStandardsPath(guide.toString()));
        assertEquals("规范", files.readTextFile(guide.toString(), null).get("content"));
        assertEquals("source", files.readTextFile(source.toString(), null).get("content"), "内部任务仍按原白名单访问");
    }

    @Test
    void checksActualStandardsLocationWithoutRejectingSystemAliasesAboveTheRoot() throws Exception {
        Path actual = Files.createDirectories(root.resolve("actual"));
        Path standards = Files.createDirectories(actual.resolve("standards"));
        Path repositories = Files.createDirectories(standards.resolve("workspace/repos"));
        Files.writeString(standards.resolve("guide.md"), "ok");
        Path alias = link(root.resolve("alias"), actual);
        Path allowed = alias.resolve("standards");
        var files = configured(allowed, repositories, allowed);
        assertFalse(files.isStandardsPath(allowed.resolve("workspace").toString()));
        assertFalse(files.isStandardsPath(allowed.resolve("workspace/repos").toString()));
        assertTrue(files.isStandardsPath(allowed.resolve("guide.md").toString()));
        assertEquals("ok", files.readTextFile(allowed.resolve("guide.md").toString(), null).get("content"));
    }

    @Test
    void rejectsSymlinkAtWhitelistOrSnapshotRoot() throws Exception {
        Path real = Files.createDirectories(root.resolve("real/group/project"));
        Files.writeString(real.resolve("data.txt"), "text");
        Path alias = link(root.resolve("linked"), root.resolve("real"));
        var files = configured(alias, alias, alias);
        Path directory = alias.resolve("group/project");
        assertFalse(files.allowsProject("group/project"));
        assertFalse(configured(alias, root.resolve("repos"), alias).isStandardsPath(directory.toString()));
        assertThrows(IllegalArgumentException.class, () -> files.list(directory.toString(), null, null));
        assertThrows(IllegalArgumentException.class, () -> files.searchText(directory.toString(), "text", null));
        assertThrows(IllegalArgumentException.class, () -> files.readTextFile(directory.resolve("data.txt").toString(), null));
        assertThrows(IllegalArgumentException.class, () -> files.snapshotView(alias));
    }

    @Test
    void readAndSearchApplyStrictUtf8AndRejectNulAnywhere() throws Exception {
        Path dir = Files.createDirectory(root.resolve("snapshot"));
        Files.writeString(dir.resolve("valid.txt"), "匹配 UTF-8");
        Files.writeString(dir.resolve("nul.bin"), "匹配" + "a".repeat(9000) + "\0");
        Files.write(dir.resolve("malformed.bin"), new byte[]{'U', 'T', 'F', '-', '8', (byte) 0xc3, 0x28});
        var files = serviceWithRoot().snapshotView(dir);
        assertThrows(IllegalArgumentException.class, () -> files.readTextFile("malformed.bin", null));
        assertThrows(IllegalArgumentException.class, () -> files.readTextFile("nul.bin", null));
        assertEquals("匹配 UTF-8", files.readTextFile("valid.txt", null).get("content"));
        assertEquals(1, ((List<?>) files.searchText(".", "匹配", null).get("matches")).size());
        assertEquals(1, ((List<?>) files.searchText(".", "UTF-8", null).get("matches")).size());
    }

    private RepositoryFileService configured(Path allowed, Path repositories, Path standards) {
        var dirs = new InstanceDirectories(repositories.toString(), standards.toString(), root.resolve("docs").toString(),
                "", "engineering/playbook", "");
        return new RepositoryFileService(allowed.toString(), dirs, null);
    }

    private Path link(Path alias, Path target) throws Exception {
        try {
            return Files.createSymbolicLink(alias, target);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException unavailable) {
            return org.junit.jupiter.api.Assumptions.abort("当前文件系统不能创建测试链接");
        }
    }
}
