package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.service.runtime.HostTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class WindowsAgentProcessTest {
    @Test void environmentAndCommandLineAreExplicit() {
        assertEquals("ComSpec=cmd.exe\0HOME=home\0SystemRoot=X\0",
                WindowsAgentProcess.environment(Map.of("SystemRoot", "X", "HOME", "home", "ComSpec", "cmd.exe")));
        assertThrows(AgentMemoryException.class, () -> WindowsAgentProcess.environment(Map.of(
                "SystemRoot", "X", "NODE_OPTIONS", "value")));
        assertThrows(AgentMemoryException.class, () -> WindowsAgentProcess.environment(Map.of(
                "SystemRoot", "X", "HOME", "home\0outside")));
        assertEquals("\"\"", WindowsAgentProcess.quote(""));
        assertEquals("\"C:\\a b\\末尾\\\\\"", WindowsAgentProcess.quote("C:\\a b\\末尾\\"));
        assertEquals("\"a\\\"b\"", WindowsAgentProcess.quote("a\"b"));
        assertThrows(AgentMemoryException.class, () -> WindowsAgentProcess.quote("a\0b"));
    }

    @Test void neverStartAnExecutableOutsideTheProjection(@TempDir Path temp) {
        var root = temp.resolve(".agent-turns/employee").resolve(UUID.randomUUID().toString());
        var invalid = new ProcessBuilder("node", "--help").directory(root.resolve("work").toFile());
        assertThrows(AgentMemoryException.class, () -> WindowsAgentProcess.start(invalid, root));
        assertFalse(Files.exists(root));
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void isolatedRuntimeStartup(@TempDir Path temp) throws Exception {
        Path root = temp.toRealPath().resolve(".agent-turns/employee").resolve(UUID.randomUUID().toString());
        for (String folder : List.of("work", "runtime", "tmp", "home", "storage", "turn/logs")) {
            Files.createDirectories(root.resolve(folder));
        }
        Path node = Files.copy(Path.of(HostTools.executable("node")), root.resolve("runtime/node.exe"));
        var builder = new ProcessBuilder(node.toString()).directory(root.resolve("work").toFile());
        WindowsZCodeSandbox.configureEnvironment(builder, root);
        WindowsAgentProcess.verify(builder, root);
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void runtimePackageInheritsReadOnlyAccess(@TempDir Path temp) throws Exception {
        Path root = temp.toRealPath().resolve(".agent-turns/employee").resolve(UUID.randomUUID().toString());
        for (String folder : List.of("work", "runtime/glm", "tmp", "home", "storage", "turn/logs")) {
            Files.createDirectories(root.resolve(folder));
        }
        Path packages = Files.createDirectory(temp.resolve("packages"));
        Files.writeString(Files.createDirectory(packages.resolve("plugin")).resolve("probe.cjs"), "module.exports=123");
        Path node = Files.copy(Path.of(HostTools.executable("node")), root.resolve("runtime/node.exe"));
        var builder = new ProcessBuilder(node.toString(), "-e", """
                const fs = require('node:fs');
                const target = '../runtime/glm/packages/plugin/probe.cjs';
                if (require(target) !== 123) process.exit(31);
                for (const check of [() => fs.openSync(target, 'r+'), () => fs.unlinkSync(target),
                                     () => fs.writeFileSync(target+'.replacement', 'x')]) {
                  try { check(); process.exit(32); } catch (e) {
                    if (e.code !== 'EPERM' && e.code !== 'EACCES') process.exit(33);
                  }
                }
                """).directory(root.resolve("work").toFile());
        WindowsZCodeSandbox.configureEnvironment(builder, root);
        var process = WindowsAgentProcess.start(builder, root, true, packages);
        try (var ignored = process.getInputStream()) {
            try {
                assertTrue(process.waitFor(20, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue(), process::diagnosticTags);
                assertTrue(process.confirmedStopped());
            } finally {
                assertTrue(AgentCliProcessProbe.stopTree(process, new java.util.LinkedHashMap<>()));
            }
        }
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void isolatedCommandStreams(@TempDir Path temp) throws Exception {
        Path root = temp.toRealPath().resolve(".agent-turns/employee").resolve(UUID.randomUUID().toString());
        for (String folder : List.of("work", "runtime", "tmp", "home", "storage", "turn/logs")) {
            Files.createDirectories(root.resolve(folder));
        }
        Path node = Files.copy(Path.of(HostTools.executable("node")), root.resolve("runtime/node.exe"));
        WindowsZCodeSandbox.projectStdio(root);
        Path script = root.resolve("runtime/wh-windows-stdio-test.cjs");
        try (var stream = getClass().getResourceAsStream("/agent/wh-windows-stdio-test.cjs")) {
            Files.copy(java.util.Objects.requireNonNull(stream), script);
        }
        var builder = new ProcessBuilder(node.toString(), script.toString()).directory(root.resolve("work").toFile());
        WindowsZCodeSandbox.configureEnvironment(builder, root);
        WindowsAgentProcess.verify(builder, root);
        var process = WindowsAgentProcess.start(builder, root, true);
        try {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), "标准流验证超时");
            assertTrue(process.confirmedStopped());
            String result;
            try (var output = process.getInputStream()) {
                result = new String(output.readNBytes(512), StandardCharsets.US_ASCII);
            }
            assertEquals(0, process.exitValue(), () -> result.lines().filter(line ->
                    line.matches("(FAIL|TIMEOUT) [a-zA-Z_0-9 .:-]{1,125}")).findFirst().orElse("probe=" + process.diagnosticTags()));
            assertTrue(result.contains("PASS Windows LOCAL"));
        } finally {
            assertTrue(AgentCliProcessProbe.stopTree(process, new java.util.LinkedHashMap<>()));
        }
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void realWindowsAccountAndJob(@TempDir Path temp) throws Exception {
        Path root = temp.toRealPath().resolve(".agent-turns/employee").resolve(UUID.randomUUID().toString());
        for (String folder : List.of("work", "runtime", "tmp", "home", "storage", "turn/logs")) {
            Files.createDirectories(root.resolve(folder));
        }
        Path node = root.resolve("runtime/node.exe");
        Files.copy(Path.of(HostTools.executable("node")), node);
        var stdio = WindowsZCodeSandbox.projectStdio(root);
        var builder = new ProcessBuilder(node.toString(), "--require", stdio.toString(), "-e", """
                const shell = require('node:child_process').spawnSync(process.env.ComSpec, ['/d','/c','echo WH-NATIVE'],
                                                                     { encoding:'utf8', timeout:5000 });
                if (shell.status !== 0 || shell.stdout.trim() !== 'WH-NATIVE') process.exit(21);
                const child = require('node:child_process').spawn(process.execPath, ['-e','setInterval(()=>{},5000)'],
                                                                 {stdio:'ignore'});
                child.on('error', () => process.exit(20));
                child.on('spawn', () => {
                  process.stdout.write(String(child.pid)+'\\n');
                  process.stdin.once('data', data => {
                    process.stdout.write(data, () => process.exit(0));
                  });
                });
                """).directory(root.resolve("work").toFile());
        WindowsZCodeSandbox.configureEnvironment(builder, root);
        for (String key : List.of("USERPROFILE", "APPDATA", "LOCALAPPDATA", "HOME", "TEMP", "TMP")) {
            assertTrue(Path.of(builder.environment().get(key)).startsWith(root), key);
        }
        assertNull(builder.environment().get("NODE_OPTIONS"));
        WindowsAgentProcess.verify(builder, root);
        // 同一个工位切换 profile，模型入口不继承探针的身份。验证正常退出与主动取消两种收尾。
        for (boolean cancel : List.of(false, true)) {
            var process = WindowsAgentProcess.start(builder, root, true);
            var stdout = process.inputReader(StandardCharsets.UTF_8);
            try {
                assertTrue(process.info().startInstant().isPresent());
                var line = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try { return stdout.readLine(); }
                    catch (java.io.IOException ex) { throw new java.io.UncheckedIOException(ex); }
                });
                var printed = line.get(15, TimeUnit.SECONDS);
                if (printed == null) process.waitFor(5, TimeUnit.SECONDS);
                assertNotNull(printed, () -> "未取得子进程号，退出码=" + (process.isAlive() ? "未知" : process.exitValue())
                        + " probe=" + process.diagnosticTags());
                var pid = Long.parseLong(printed);
                var child = ProcessHandle.of(pid).orElseThrow();
                assertTrue(child.isAlive());
                if (cancel) {
                    process.destroyForcibly();
                } else {
                    process.getOutputStream().write("ping\n".getBytes(StandardCharsets.UTF_8));
                }
                assertTrue(process.waitFor(15, TimeUnit.SECONDS));
                assertTrue(process.confirmedStopped());
                assertFalse(child.isAlive());
                if (!cancel) {
                    assertEquals(0, process.exitValue());
                    assertEquals("ping", stdout.readLine());
                }
                assertNull(stdout.readLine());
            } finally {
                process.destroyForcibly();
                stdout.close();
            }
        }
    }
}
