package cn.aslight.workhub.service.agent;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static cn.aslight.workhub.service.agent.AgentMemoryException.isolation;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 只投影已选定的 Node 和 ZCode 运行文件，绝不向 AppContainer 授予原安装目录访问权。 */
final class WindowsZCodeSandbox {
    // Windows 的 --help 也要加载整个入口并回收独立 Job。并发冷启动实测会超过 30 秒。
    private static final int HELP_TIMEOUT_SECONDS = 90;
    private final Path root;
    private final int port;
    private Path packages;
    private static final System.Logger LOG = System.getLogger(WindowsZCodeSandbox.class.getName());

    WindowsZCodeSandbox(Path root, int port) {
        this.root = root;
        this.port = port;
    }

    ProcessBuilder prepare(ProcessBuilder builder) throws IOException, InterruptedException {
        long begin = System.nanoTime();
        var args = new ArrayList<>(builder.command());
        Path node = Path.of(args.get(0)).toRealPath();
        Path script = Path.of(args.get(1)).toRealPath();
        if (!node.getFileName().toString().equalsIgnoreCase("node.exe")
                || !script.getFileName().toString().equalsIgnoreCase("zcode.cjs")
                || !args.subList(2, 4).equals(List.of("app-server", "--stdio"))) throw isolation();
        Path runtime = directory(root, root.resolve("runtime"));
        copy(node, runtime.resolve("node.exe"));
        args.set(0, runtime.resolve("node.exe").toString());
        configureEnvironment(builder, root);
        builder.command(args).directory(root.resolve("work").toFile());
        // 探针只运行已投影的 Node 内置模块。先验证工位，再为协议预检及正式 CLI 逐项投影扩展包。
        WindowsAgentProcess.verify(builder, root);
        Path glm = directory(root, runtime.resolve("glm"));
        copy(script, glm.resolve("zcode.cjs"));
        // 帮助命令只需入口。正式进程创建前复制完整扩展，避免给每一个静态文件反复重写 ACL。
        Path bundle = script.resolveSibling("packages");
        if (Files.isDirectory(bundle, NOFOLLOW_LINKS)) {
            WindowsAgentFiles.check(bundle);
            packages = bundle;
        }
        Path defaults = script.getParent().getParent().resolve("config/default.json");
        if (Files.isRegularFile(defaults, NOFOLLOW_LINKS)) {
            copy(defaults, directory(root, runtime.resolve("config")).resolve("default.json"));
        }
        Path bridge = runtime.resolve("bridge.cjs");
        write(root, bridge, WindowsAgentBridge.module(port));
        args.set(1, glm.resolve("zcode.cjs").toString());
        args.addAll(1, List.of("--require", projectStdio(root).toString(), "--require", bridge.toString()));
        LOG.log(System.Logger.Level.INFO, "Windows runtime prepareMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin));
        return builder.command(args);
    }

    static Path projectStdio(Path root) throws IOException {
        var file = root.resolve("runtime/wh-windows-stdio.cjs");
        try (var module = WindowsZCodeSandbox.class.getResourceAsStream("/agent/wh-windows-stdio.cjs")) {
            if (module == null) throw new IOException("缺少 Windows 子进程通信模块");
            write(root, file, module.readAllBytes());
        }
        return file;
    }

    /** 正式进程与各项探针共享同一份清单，所有用户目录都指向本轮工位。 */
    static void configureEnvironment(ProcessBuilder builder, Path root) throws IOException {
        var runtime = root.resolve("runtime");
        var env = builder.environment();
        Path system = Path.of(Objects.requireNonNull(System.getenv("SystemRoot"))).toRealPath();
        if (!system.isAbsolute()) throw isolation();
        env.clear();
        env.put("SystemRoot", system.toString());
        env.put("WINDIR", system.toString());
        env.put("ComSpec", system.resolve("System32/cmd.exe").toString());
        env.put("PATH", runtime + ";" + system.resolve("System32") + ";" + system.resolve("System32/WindowsPowerShell/v1.0"));
        env.put("PATHEXT", ".COM;.EXE;.BAT;.CMD");
        env.put("LANG", "en_US.UTF-8");
        for (String key : List.of("HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "ZCODE_DATA_BASE_DIR")) {
            env.put(key, root.resolve("home").toString());
        }
        for (String key : List.of("TMP", "TEMP", "TMPDIR")) env.put(key, root.resolve("tmp").toString());
        env.put("ZCODE_STORAGE_DIR", root.resolve("storage").toString());
        env.put("ZCODE_SESSION_DB_PATH", root.resolve("storage/session.db").toString());
        env.put("ZCODE_LOG_DIR", root.resolve("turn/logs").toString());
        env.put("ZCODE_BUILTIN_PROVIDER_CONFIG_FILE", root.resolve("turn/builtin.json").toString());
        env.put("ZCODE_PERSONAL_PROVIDER_CONFIG_FILE", root.resolve("turn/provider.json").toString());
    }

    private void copy(Path file, Path dest) throws IOException {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || file.startsWith(root.getParent().getParent().getParent())) {
            throw isolation();
        }
        WindowsAgentFiles.project(file, dest, false);
    }

    void checkHelp(ProcessBuilder builder) throws IOException, InterruptedException {
        var args = builder.command();
        // 与正式 CLI 相同的子进程适配，帮助检查没有模型或 MCP 出口。
        int position = args.indexOf("app-server");
        var probe = new ProcessBuilder(args.getFirst(), "--require", args.get(2), args.get(position - 1), "--help")
                .directory(builder.directory());
        probe.environment().clear();
        probe.environment().putAll(builder.environment());
        long begin = System.nanoTime();
        verifyHelp(WindowsAgentProcess.start(probe, root, true), begin);
    }

    static void verifyHelp(WindowsAgentProcess process, long begin) throws InterruptedException {
        try {
            var data = new ByteArrayOutputStream();
            var reader = Thread.ofPlatform().daemon().name("agent-help-read").start(() -> {
                try (var input = process.getInputStream()) { data.writeBytes(input.readNBytes(65537)); }
                catch (IOException ignored) { }
            });
            if (!process.waitFor(HELP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                LOG.log(System.Logger.Level.WARNING, "Windows runtime help=TIMEOUT");
                throw isolation();
            }
            reader.join(1500);
            if (reader.isAlive() || process.exitValue() != 0 || data.size() > 65536
                    || !utf8(data.toByteArray()).contains("app-server")) {
                LOG.log(System.Logger.Level.WARNING, "Windows runtime helpExit=" + process.exitValue()
                        + " bytes=" + data.size() + " probe=" + process.diagnosticTags());
                throw isolation();
            }
            LOG.log(System.Logger.Level.INFO, "Windows runtime helpMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin));
        } finally {
            if (!AgentCliProcessProbe.stopTree(process, new LinkedHashMap<>())) throw isolation();
        }
    }

    Process start(ProcessBuilder builder) throws IOException {
        var process = WindowsAgentProcess.start(builder, root, false, packages);
        try {
            return new WindowsAgentBridge(process, port);
        } catch (IOException | RuntimeException ex) {
            process.destroyForcibly();
            throw ex;
        }
    }
}
