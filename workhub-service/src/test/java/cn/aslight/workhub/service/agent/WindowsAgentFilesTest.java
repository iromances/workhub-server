package cn.aslight.workhub.service.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;
import static java.nio.file.StandardOpenOption.*;
import static org.junit.jupiter.api.Assertions.*;

class WindowsAgentFilesTest {
    @TempDir Path root;

    @Test void rejectsDeviceAliasesStreamsAndPathComponentsBeforeCallingWindows() {
        for (String name : List.of("", ".", "..", "x.", "x ", "NUL", "Lpt1.txt", "COM².log", "nul .txt",
                "conin$", "conout$.log", "report:stream", "x/y", "x\\y", "a\u0000b", "\uD800")) {
            assertThrows(AgentMemoryException.class, () -> WindowsAgentFiles.checkName(name), name);
        }
        for (String name : List.of(".memory-store", "CONTEXT.md", "报告 1.json", ".proof-" + id())) {
            assertDoesNotThrow(() -> WindowsAgentFiles.checkName(name));
        }
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void readsTheValidatedHandleAndRejectsAnOpenWriterOrAnotherTurn() throws Exception {
        Path work = Files.createDirectory(root.resolve("work"));
        Path report = work.resolve("本轮/报告.json");
        assertEquals(report, checked(work, report));
        assertThrows(AgentMemoryException.class, () -> WindowsAgentFiles.check(report));
        Files.createDirectories(report.getParent());
        byte[] content = bytes("{\"synthetic\":true}");
        Files.write(report, content);
        assertArrayEquals(content, readLive(work, report, content.length));
        assertArrayEquals(content, read(root, report, content.length));
        assertEquals(400, assertThrows(AgentMemoryException.class,
                () -> readLive(work, report, content.length - 1)).status());
        assertThrows(AgentMemoryException.class, () -> readLive(work, report.getParent(), 50));
        assertThrows(AgentMemoryException.class, () -> readLive(work, root.resolve("other/report"), 50));
        try (var writer = FileChannel.open(report, WRITE)) {
            assertThrows(AgentMemoryException.class, () -> readLive(work, report, 50));
        }
        assertArrayEquals(content, readLive(work, report, 50));
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void hardLinkAndJunctionCannotExposeAnotherEmployee() throws Exception {
        Path work = Files.createDirectory(root.resolve("work"));
        Path other = Files.createDirectory(root.resolve("other"));
        Path original = Files.writeString(other.resolve("result"), "synthetic");
        Path link = Files.createLink(work.resolve("link"), original);
        assertThrows(AgentMemoryException.class, () -> readLive(work, link, 50));
        assertThrows(AgentMemoryException.class, () -> read(root, original, 50));
        Files.writeString(work.resolve("allowed"), "synthetic");
        var grants = new AtomicInteger();
        assertThrows(AgentMemoryException.class, () -> WindowsAgentFiles.updateTreeSecurity(work,
                (path, handle) -> grants.incrementAndGet()));
        assertEquals(0, grants.get(), "文件树全部通过检查之前不得授予任何权限");
        Files.delete(link);
        // 仅在隔离的测试目录内创建合成目录联接，Windows 普通账号无需符号链接特权。
        var process = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", "work\\junction", "other")
                .directory(root.toFile()).start();
        assertEquals(0, process.waitFor());
        var junction = work.resolve("junction");
        try {
            assertThrows(AgentMemoryException.class, () -> checked(work, junction.resolve("missing")));
            assertThrows(AgentMemoryException.class, () -> readLive(work, junction.resolve("result"), 50));
            assertThrows(AgentMemoryException.class, () -> WindowsAgentFiles.check(junction));
            assertThrows(AgentMemoryException.class, () -> WindowsAgentFiles.updateTreeSecurity(work,
                    (path, handle) -> grants.incrementAndGet()));
            assertEquals(0, grants.get());
            assertThrows(IOException.class, () -> removeTree(work));
        } finally {
            Files.delete(junction);
        }
        assertEquals("synthetic", Files.readString(original));
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void projectsOnlyVerifiedRuntimeFilesAndNeverReplacesTargets() throws Exception {
        Path from = Files.createDirectory(root.resolve("from"));
        Path nested = Files.createDirectories(from.resolve("包/assets"));
        Path file = nested.resolve("asset.bin");
        byte[] sample = new byte[65536 * 2 + 17];
        new java.util.Random(2).nextBytes(sample);
        Files.write(file, sample);
        Files.createFile(from.resolve("empty"));
        Path to = root.resolve("to");
        WindowsAgentFiles.project(from, to, true);
        assertArrayEquals(sample, Files.readAllBytes(to.resolve(from.relativize(file))));
        assertEquals(0, Files.size(to.resolve("empty")));
        assertThrows(AgentMemoryException.class, () -> WindowsAgentFiles.project(from, to, true));
        assertThrows(AgentMemoryException.class, () -> WindowsAgentFiles.project(file, to.resolve("empty"), false));
        assertEquals(0, Files.size(to.resolve("empty")));
        try (var writer = FileChannel.open(file, WRITE)) {
            assertThrows(AgentMemoryException.class, () -> WindowsAgentFiles.project(file, root.resolve("copy"), false));
        }
        Files.createLink(from.resolve("alias"), file);
        assertThrows(AgentMemoryException.class, () -> WindowsAgentFiles.project(from, root.resolve("bad"), true));
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void securityWalkUsesPinnedHandlesInPostOrderAndReleasesEachAfterUse() throws Exception {
        Path tree = Files.createDirectory(root.resolve("projection"));
        Path packages = Files.createDirectories(tree.resolve("runtime/glm/packages"));
        Path live = Files.writeString(packages.resolve("fixture"), "synthetic");
        for (int i = 0; i < 64; i++) Files.writeString(packages.resolve("sample-" + i), "synthetic");
        var grants = new ArrayList<Path>();
        try (var writer = FileChannel.open(live, WRITE)) {
            assertThrows(AgentMemoryException.class, () -> WindowsAgentFiles.updateTreeSecurity(tree,
                    (path, handle) -> grants.add(path)));
            assertTrue(grants.isEmpty());
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            grants.clear();
            WindowsAgentFiles.updateTreeSecurity(tree, (path, handle) -> {
                assertNotEquals(0, handle.address());
                grants.add(path);
                if (path.equals(tree.relativize(live))) {
                    assertThrows(IOException.class, () -> Files.writeString(live, "changed"));
                    assertThrows(IOException.class, () -> Files.move(packages, tree.resolve("moved")));
                }
            });
            assertEquals(69, grants.size());
            assertEquals(grants.size(), new HashSet<>(grants).size());
            assertEquals(List.of(Path.of("runtime/glm/packages"), Path.of("runtime/glm"), Path.of("runtime"), Path.of("")),
                    grants.subList(grants.size() - 4, grants.size()));
        }
        assertEquals("synthetic", Files.readString(live));
        assertDoesNotThrow(() -> Files.move(packages, tree.resolve("moved")));
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void removesOnlyThePinnedDirectoryTree() throws Exception {
        Path active = Files.createDirectory(root.resolve("work"));
        Files.writeString(active.resolve("keep"), "synthetic");
        Path stale = Files.createDirectory(root.resolve("stale"));
        Path nested = Files.createDirectories(stale.resolve("a/b/中文"));
        Files.writeString(nested.resolve("one"), "synthetic");
        Files.writeString(nested.resolve("two"), "synthetic");
        Files.writeString(stale.resolve("sibling"), "synthetic");
        removeTree(stale);
        removeTree(stale);
        assertTrue(Files.notExists(stale));
        assertEquals("synthetic", Files.readString(active.resolve("keep")));
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void probeIdentityIsStableAndExclusiveLockLeavesNonceReadable() throws Exception {
        String nonce = id();
        Path file = Files.writeString(root.resolve("proof"), nonce);
        Object old = WindowsAgentFiles.proofKey(file, nonce.length());
        try (var channel = FileChannel.open(file, READ, WRITE);
             var lock = AgentMemoryStorageProbe.proofLock(channel)) {
            assertTrue(lock.isValid());
            assertFalse(lock.overlaps(0, 8192));
            assertEquals(nonce.length(), channel.size());
            try (var peer = FileChannel.open(file, READ, WRITE)) {
                assertThrows(java.nio.channels.OverlappingFileLockException.class,
                        () -> AgentMemoryStorageProbe.proofLock(peer));
            }
            assertEquals(nonce, Files.readString(file));
            assertEquals(old, WindowsAgentFiles.proofKey(file, nonce.length()));
        }
        Files.move(file, root.resolve("old"));
        Files.writeString(file, nonce);
        assertNotEquals(old, WindowsAgentFiles.proofKey(file, nonce.length()));
    }
}
