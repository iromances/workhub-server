package cn.aslight.workhub.service.runtime;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class HostTools {
    private HostTools() {}

    public static boolean windows() {
        return File.separatorChar == '\\';
    }

    public static boolean windowsEnvironment(String key) {
        return windows() && Set.of("PATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "USERPROFILE",
                "LOCALAPPDATA", "APPDATA").contains(key.toUpperCase(Locale.ROOT));
    }

    /** git 取运行账号 PATH 上的程序；不再支持用环境变量指定别的程序。 */
    public static String git() {
        return executable("git");
    }

    /** 按名称读取运行账号的环境变量，未设置时取 fallback。 */
    public static String environment(String name, String fallback) {
        return environmentValue(System.getenv(), name, fallback);
    }

    public static String executable(String command) {
        return executable(command, System.getenv());
    }

    /** 在给定环境的 PATH 里按名称查找；公开入口传的是运行账号的环境。 */
    static String executable(String command, Map<String, String> environment) {
        if (command == null || command.isBlank() || command.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("本机程序名无效");
        Path input = Path.of(command);
        if (input.isAbsolute()) return requireProgram(input);
        if (!command.matches("[a-zA-Z0-9_.-]+")) throw new IllegalArgumentException("请指定程序名或完整路径");
        String name = windows() && !command.toLowerCase(Locale.ROOT).endsWith(".exe") ? command + ".exe" : command;
        for (String entry : environmentValue(environment, "PATH", "").split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (entry.isBlank()) continue;
            Path folder = Path.of(entry);
            if (!folder.isAbsolute()) continue;
            Path candidate = folder.resolve(name);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return requireProgram(candidate);
        }
        throw new IllegalArgumentException("运行账号未找到已安装的程序：" + command);
    }

    private static String requireProgram(Path path) {
        if (!Files.isRegularFile(path) || !Files.isExecutable(path)
                || windows() && !path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".exe")) {
            throw new IllegalArgumentException("程序不存在或无法直接执行：" + path);
        }
        return path.normalize().toString();
    }

    /**
     * 环境变量名在 Windows 上不区分大小写（PATH 通常写作 Path），而 System.getenv() 的 Map 按名称精确匹配。
     * 名称完全一致优先；没有时仅在 Windows 上取第一个仅大小写不同的变量；都没有取 fallback。
     */
    static String environmentValue(Map<String, String> environment, String name, String fallback) {
        return environmentValue(windows(), environment, name, fallback);
    }

    static String environmentValue(boolean windows, Map<String, String> environment, String name, String fallback) {
        String differedOnlyByCase = null;
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            if (entry.getKey().equals(name)) return entry.getValue();
            if (differedOnlyByCase == null && windows && entry.getKey().equalsIgnoreCase(name)) {
                differedOnlyByCase = entry.getValue();
            }
        }
        return differedOnlyByCase != null ? differedOnlyByCase : fallback;
    }
}
