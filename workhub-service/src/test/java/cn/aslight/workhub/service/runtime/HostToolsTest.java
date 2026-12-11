package cn.aslight.workhub.service.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 按名称查找本机程序：Windows 上环境变量名写作 Path（从资源管理器、IDEA 启动）或 PATH（Git Bash）都要能找到，
 * 找不到时的文案不变；按名称读取环境变量时同样兼容大小写。
 */
class HostToolsTest {
    private static final String NOT_FOUND = "运行账号未找到已安装的程序：";
    @TempDir Path directory;

    /** 临时目录下放一个空的「程序」：Windows 上空 .exe 即可执行，其他系统给可执行位。 */
    private Path program(String name) throws Exception {
        Path file = directory.resolve(name);
        Files.createFile(file);
        if (!HostTools.windows()) Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"));
        return file;
    }

    /** PATH 串：空白项、相对路径、不存在的目录排在前面，查找时应被跳过。 */
    private String pathWithSkippedEntries() {
        return "" + File.pathSeparator + "relative" + File.pathSeparator + directory.resolve("missing") + File.pathSeparator + directory;
    }

    @Test void exactNameWinsOverANameThatDiffersOnlyByCase() {
        Map<String, String> environment = Map.of("Path", "cased", "PATH", "exact");
        assertEquals("exact", HostTools.environmentValue(true, environment, "PATH", "fallback"));
        assertEquals("exact", HostTools.environmentValue(false, environment, "PATH", "fallback"));
    }

    @Test void windowsFallsBackToANameThatDiffersOnlyByCase() {
        assertEquals("cased", HostTools.environmentValue(true, Map.of("Path", "cased"), "PATH", "fallback"));
        assertEquals("fallback", HostTools.environmentValue(false, Map.of("Path", "cased"), "PATH", "fallback"));
    }

    @Test void missingVariableYieldsTheFallbackAndAnEmptyValueIsKept() {
        assertEquals("fallback", HostTools.environmentValue(true, Map.of("OTHER", "x"), "PATH", "fallback"));
        assertEquals("", HostTools.environmentValue(true, Map.of("PATH", ""), "PATH", "fallback"));
    }

    @Test void findsTheProgramInADirectoryOfThePath() throws Exception {
        Path node = program(HostTools.windows() ? "node.exe" : "node");
        assertEquals(node.toString(), HostTools.executable("node", Map.of("PATH", pathWithSkippedEntries())));
    }

    @Test void reportsNotFoundWithTheProgramName() throws Exception {
        program(HostTools.windows() ? "git.exe" : "git");
        assertEquals(NOT_FOUND + "node", assertThrows(IllegalArgumentException.class,
                () -> HostTools.executable("node", Map.of())).getMessage());
        assertEquals(NOT_FOUND + "node", assertThrows(IllegalArgumentException.class,
                () -> HostTools.executable("node", Map.of("PATH", directory.resolve("missing").toString()))).getMessage());
    }

    @Test void absolutePathBypassesThePathLookup() throws Exception {
        Path node = program(HostTools.windows() ? "node.exe" : "node");
        assertEquals(node.toString(), HostTools.executable(node.toString(), Map.of()));
    }

    @Test void rejectsInvalidProgramNamesWithTheExistingMessages() {
        assertEquals("本机程序名无效", assertThrows(IllegalArgumentException.class, () -> HostTools.executable(" ", Map.of())).getMessage());
        assertEquals("本机程序名无效", assertThrows(IllegalArgumentException.class, () -> HostTools.executable("bad\nname", Map.of())).getMessage());
        assertEquals("请指定程序名或完整路径", assertThrows(IllegalArgumentException.class,
                () -> HostTools.executable("not a name", Map.of())).getMessage());
    }

    @Test @EnabledOnOs(OS.WINDOWS) void findsTheProgramWhenThePathVariableIsNamedPathOnWindows() throws Exception {
        Path node = program("node.exe");
        assertEquals(node.toString(), HostTools.executable("node", Map.of("Path", directory.toString())));
    }

    @Test @EnabledOnOs(OS.WINDOWS) void requiresAnExeFileOnWindows() throws Exception {
        Path git = program("git");
        assertEquals(NOT_FOUND + "git", assertThrows(IllegalArgumentException.class,
                () -> HostTools.executable("git", Map.of("PATH", directory.toString()))).getMessage());
        assertEquals("程序不存在或无法直接执行：" + git, assertThrows(IllegalArgumentException.class,
                () -> HostTools.executable(git.toString(), Map.of())).getMessage());
    }

    @Test @EnabledOnOs({OS.LINUX, OS.MAC}) void doesNotTreatPathAsThePathVariableOnOtherSystems() throws Exception {
        program("node");
        assertEquals(NOT_FOUND + "node", assertThrows(IllegalArgumentException.class,
                () -> HostTools.executable("node", Map.of("Path", directory.toString()))).getMessage());
    }

    /** 公开入口读的是本进程环境：起一个只替换了指定变量的子 JVM 调用它，变量名按需存成 Path 或小写。 */
    @Test @EnabledOnOs(OS.WINDOWS) void publicEntryReadsThePathVariableNamedPathOnWindows() throws Exception {
        Path node = program("node.exe");
        assertEquals(node.toString(), probe(Map.of("Path", directory.toString()), "executable", "node"));
        assertEquals("来自小写变量名", probe(Map.of("workhub_docs_root", "来自小写变量名"), "environment", "WORKHUB_DOCS_ROOT", "fallback"));
    }

    @Test @EnabledOnOs({OS.LINUX, OS.MAC}) void publicEntryReadsThePathVariableNamedPathOnOtherSystems() throws Exception {
        Path node = program("node");
        assertEquals(node.toString(), probe(Map.of("PATH", directory.toString()), "executable", "node"));
        assertEquals("FAIL " + NOT_FOUND + "node", probe(Map.of("Path", directory.toString()), "executable", "node"));
    }

    /** 已删除的 WORKHUB_GIT_EXECUTABLE：设置成不存在的路径也不再影响 git()。 */
    @Test void gitIsLookedUpInThePathAndIgnoresTheRemovedOverride() throws Exception {
        Path git = program(HostTools.windows() ? "git.exe" : "git");
        Map<String, String> variables = new HashMap<>();
        variables.put(HostTools.windows() ? "Path" : "PATH", directory.toString());
        variables.put("WORKHUB_GIT_EXECUTABLE", directory.resolve("missing").resolve(git.getFileName().toString()).toString());
        assertEquals(git.toString(), probe(variables, "git"));
    }

    /** 子 JVM 只用 HostTools 与探针所在的类目录，标准输出按 UTF-8 读回。 */
    private String probe(Map<String, String> variables, String... arguments) throws Exception {
        String classes = Path.of(HostTools.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String tests = Path.of(HostToolsProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", HostTools.windows() ? "java.exe" : "java").toString(),
                "-Dstdout.encoding=UTF-8", "-cp", classes + File.pathSeparator + tests, HostToolsProbe.class.getName()));
        command.addAll(List.of(arguments));
        var builder = new ProcessBuilder(command);
        var environment = builder.environment();
        environment.keySet().removeIf(key -> variables.keySet().stream().anyMatch(key::equalsIgnoreCase));
        environment.putAll(variables);
        Process process = builder.start();
        try {
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(60, TimeUnit.SECONDS)) fail("子 JVM 未在 60 秒内退出: " + output);
            assertEquals(0, process.exitValue(), output);
            return output.strip();
        } finally {
            process.destroyForcibly();
        }
    }
}
