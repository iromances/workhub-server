package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.service.runtime.HostTools;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 定位本机运行 ZCode 所需的两样东西。接入配置留空或填 zcode 时使用：本机环境变量优先，其次取安装器登记的安装位置。
 * 不安装、不升级，也不改写任何 ZCode 配置。
 */
final class ZCodeLocator {
    /** 本机覆盖项：安装目录或 zcode.cjs 的绝对路径，供安装位置未登记的情况使用。 */
    static final String EXECUTABLE_ENVIRONMENT = "WORKHUB_ZCODE_EXECUTABLE";
    /** 本机覆盖项：运行 zcode.cjs 的 node 程序绝对路径，供运行账号的 PATH 上没有兼容版本的情况使用。 */
    static final String NODE_ENVIRONMENT = "WORKHUB_ZCODE_NODE";
    static final String NOT_FOUND = "本机未找到已安装的 ZCode，请填写 zcode.cjs 的绝对路径或设置环境变量 " + EXECUTABLE_ENVIRONMENT;
    private static final String QUERY_FAILED = "无法查询本机 ZCode 安装位置，请填写 zcode.cjs 的绝对路径或设置环境变量 " + EXECUTABLE_ENVIRONMENT;

    private static final String SCRIPT = "resources/glm/zcode.cjs";
    private static final List<String> UNINSTALL_KEYS = List.of(
            "HKLM:\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall",
            "HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall",
            "HKLM:\\Software\\WOW6432Node\\Microsoft\\Windows\\CurrentVersion\\Uninstall",
            "HKCU:\\Software\\WOW6432Node\\Microsoft\\Windows\\CurrentVersion\\Uninstall");

    private final boolean windows;
    private final Path home;
    private final Supplier<String> override;
    private final Supplier<String> nodeOverride;
    private final Supplier<List<String>> windowsInstallations;
    private volatile Path cached;

    ZCodeLocator(boolean windows, Path home, Supplier<String> override, Supplier<String> nodeOverride,
                 Supplier<List<String>> windowsInstallations) {
        this.windows = windows;
        this.home = home;
        this.override = override;
        this.nodeOverride = nodeOverride;
        this.windowsInstallations = windowsInstallations;
    }

    static ZCodeLocator host() {
        return new ZCodeLocator(HostTools.windows(), Path.of(System.getProperty("user.home")),
                () -> System.getenv(EXECUTABLE_ENVIRONMENT), () -> System.getenv(NODE_ENVIRONMENT), ZCodeLocator::registeredInstallations);
    }

    /** 配置留空时的运行程序：本机环境变量 WORKHUB_ZCODE_NODE 优先，否则取 PATH 上的 node。 */
    String node(String configured) {
        if (configured != null && !configured.isBlank()) return configured.trim();
        String override = nodeOverride.get();
        return override == null || override.isBlank() ? "node" : override.trim();
    }

    /** 本机 zcode.cjs；找不到时说明如何显式配置。定位成功后复用，文件被移走时重新定位。 */
    synchronized Path script() {
        if (cached != null && Files.isRegularFile(cached)) return cached;
        Path located = override();
        if (located == null) located = windows ? windows() : mac();
        if (located == null) throw new IllegalArgumentException(NOT_FOUND);
        cached = located;
        return located;
    }

    private Path override() {
        String value = override.get();
        if (value == null || value.isBlank()) return null;
        if (value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0) throw new IllegalArgumentException("环境变量 " + EXECUTABLE_ENVIRONMENT + " 路径无效");
        Path path = Path.of(value.trim());
        if (!path.isAbsolute()) throw new IllegalArgumentException("环境变量 " + EXECUTABLE_ENVIRONMENT + " 须使用绝对路径");
        Path candidate = value.trim().toLowerCase(Locale.ROOT).endsWith(".cjs") ? path : path.resolve(SCRIPT);
        if (!Files.isRegularFile(candidate)) throw new IllegalArgumentException("环境变量 " + EXECUTABLE_ENVIRONMENT + " 指向的 ZCode 不存在：" + candidate);
        return candidate;
    }

    private Path windows() {
        for (String installation : windowsInstallations.get()) {
            if (installation == null || installation.isBlank()) continue;
            try {
                Path candidate = Path.of(installation.trim()).resolve(SCRIPT);
                if (Files.isRegularFile(candidate)) return candidate;
            } catch (InvalidPathException ignored) {
                // 登记值不是合法路径时跳过，继续看下一条登记。
            }
        }
        return null;
    }

    private Path mac() {
        for (Path applications : List.of(Path.of("/Applications"), home.resolve("Applications"))) {
            Path candidate = applications.resolve("ZCode.app/Contents").resolve(SCRIPT);
            if (Files.isRegularFile(candidate)) return candidate;
        }
        return null;
    }

    /** 安装器登记在卸载项里的 ZCode 安装目录，自定义安装盘符也以此为准。 */
    private static List<String> registeredInstallations() {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot == null || systemRoot.isBlank()) return List.of();
        Path powershell = Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        if (!Files.isRegularFile(powershell)) return List.of();
        String script = "[Console]::OutputEncoding=[Text.Encoding]::UTF8; Get-ItemProperty '"
                + String.join("\\*','", UNINSTALL_KEYS) + "\\*' -ErrorAction SilentlyContinue"
                + " | Where-Object { $_.DisplayName -like 'ZCode*' -and $_.InstallLocation }"
                + " | ForEach-Object { $_.InstallLocation }";
        Process process = null;
        try {
            process = new ProcessBuilder(powershell.toString(), "-NoProfile", "-NonInteractive", "-Command", script)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            Process running = process;
            byte[] output;
            try (var stream = running.getInputStream()) {
                output = stream.readNBytes(65537);
            }
            boolean finished;
            try {
                finished = running.waitFor(30, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(QUERY_FAILED, ex);
            }
            if (!finished || running.exitValue() != 0 || output.length > 65536) throw new IllegalStateException(QUERY_FAILED);
            return new String(output, StandardCharsets.UTF_8).lines()
                    .map(String::trim).filter(line -> !line.isEmpty()).toList();
        } catch (IOException ex) {
            throw new UncheckedIOException(QUERY_FAILED, ex);
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }
}
