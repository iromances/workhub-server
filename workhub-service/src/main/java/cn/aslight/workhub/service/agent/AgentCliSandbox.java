package cn.aslight.workhub.service.agent;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static cn.aslight.workhub.service.agent.AgentMemoryException.isolation;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;

/** 只使用已有执行器，拒绝无受限进程能力的环境。预检与正式执行使用同一份策略。 */
final class AgentCliSandbox {
    private static final Path EXEC = Path.of("/usr/bin/sandbox-exec");
    private final Path workspace;
    private final String profile;
    private final Path temporary;

    AgentCliSandbox(Path root, List<String> program, int port) throws IOException {
        this(root, program, port, root.resolve("tmp"));
    }

    AgentCliSandbox(Path root, List<String> program, int port, Path temp) throws IOException {
        if (!System.getProperty("os.name").startsWith("Mac") || !Files.isExecutable(EXEC)
                || program.isEmpty() || port < 1 || port > 65535) throw isolation();
        workspace = root.toRealPath();
        temporary = temp.toRealPath();
        Path bin = Path.of(program.getFirst()).toRealPath();
        StringBuilder trusted = new StringBuilder("(literal \"/bin/cat\")");
        StringBuilder parents = new StringBuilder();
        for (String path : program) {
            Path executable = Path.of(path).toRealPath();
            if (!Files.isRegularFile(executable) || executable.startsWith(workspace.getParent().getParent().getParent())) {
                throw isolation();
            }
            parents.append("(path-ancestors ").append(quote(executable)).append(")");
            trusted.append("(literal ").append(quote(executable)).append(")");
        }
        if (!Files.isExecutable(bin)) throw isolation();
        String libraries = "";
        if (program.size() == 2) {
            Path module = Path.of(program.get(1)).toRealPath();
            Path packages = module.resolveSibling("packages");
            if (module.endsWith("ZCode.app/Contents/Resources/glm/zcode.cjs")
                    && Files.isDirectory(packages, LinkOption.NOFOLLOW_LINKS)) {
                var bundled = module.getParent().getParent().resolve("config/default.json");
                libraries = "(allow file-read* file-test-existence file-map-executable (subpath " + quote(packages) + "))"
                        + "(allow file-read* file-test-existence (literal " + quote(bundled) + "))";
            }
        }
        String local = "(subpath " + quote(workspace) + ")";
        profile = "(version 1)(deny default)(import \"system.sb\")" + libraries
                + "(allow file-read* file-test-existence (literal \"/private/etc/ssl/openssl.cnf\"))"
                + "(allow sysctl-read)(allow process-info* (target self))"
                + "(allow process-exec " + trusted + ")(allow file-read* file-test-existence file-map-executable " + trusted + ")"
                + "(allow file-read* file-test-existence file-write* " + local + " (subpath " + quote(temporary) + "))"
                + "(allow network-bind network-inbound (subpath " + quote(temporary) + "))"
                + "(allow file-read-metadata file-test-existence " + parents + " (path-ancestors " + quote(workspace) + "))"
                + "(allow file-read* file-map-executable (regex #\"^/opt/homebrew/Cellar/[^/]+/[^/]+/lib/[^/]+[.]dylib$\"))"
                + "(allow network-outbound (remote ip \"localhost:" + port + "\"))";
    }

    private static String quote(Path path) {
        String raw = path.toString();
        if (raw.chars().anyMatch(Character::isISOControl)) throw isolation();
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    ProcessBuilder restrict(ProcessBuilder builder, Map<String, String> scoped) {
        var args = new ArrayList<>(List.of(EXEC.toString(), "-p", profile));
        args.addAll(builder.command());
        builder.command(args);
        builder.directory(workspace.resolve("work").toFile());
        var env = builder.environment();
        env.clear();
        String home = workspace.resolve("home").toString();
        env.put("HOME", home);
        env.put("USERPROFILE", home);
        env.put("CODEX_HOME", workspace.resolve("home/codex").toString());
        env.put("ZCODE_DATA_BASE_DIR", home);
        env.put("ZCODE_STORAGE_DIR", workspace.resolve("storage").toString());
        env.put("ZCODE_SESSION_DB_PATH", workspace.resolve("storage/session.db").toString());
        env.put("ZCODE_LOG_DIR", workspace.resolve("turn/logs").toString());
        env.put("ZCODE_BUILTIN_PROVIDER_CONFIG_FILE", workspace.resolve("turn/builtin.json").toString());
        env.put("ZCODE_PERSONAL_PROVIDER_CONFIG_FILE", workspace.resolve("turn/provider.json").toString());
        env.put("TMPDIR", temporary.toString());
        env.put("PATH", "/usr/bin:/bin");
        env.put("LANG", "en_US.UTF-8");
        env.putAll(scoped);
        return builder;
    }

    /** 新建的内外两份合成样本必须分别可读和不可读。进程崩溃不算拒绝成功。 */
    void verify() throws IOException, InterruptedException {
        Path outside = workspace.resolveSibling(".probe-" + id());
        Path inside = workspace.resolve("tmp/probe-" + id());
        String marker = id();
        write(workspace.getParent(), outside, bytes(marker));
        try {
            write(workspace, inside, bytes(marker));
            String own = run(List.of("/bin/cat", inside.toString()), 0);
            String other = run(List.of("/bin/cat", outside.toString()), 1);
            if (!marker.equals(own) || !other.isEmpty()) throw isolation();
        } finally {
            Files.deleteIfExists(inside);
            Files.deleteIfExists(outside);
        }
    }

    void checkHelp(List<String> program, boolean zcode) throws IOException, InterruptedException {
        var args = new ArrayList<>(program);
        if (!zcode) args.add("exec");
        args.add("--help");
        String help = run(args, 0);
        if (zcode ? !help.contains("app-server") : !help.contains("--json") || !help.contains("--sandbox")) {
            throw isolation();
        }
    }

    private String run(List<String> command, int expected) throws InterruptedException, IOException {
        Process process = restrict(new ProcessBuilder(command), Map.of()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            var content = new java.io.ByteArrayOutputStream();
            Thread reader = Thread.ofVirtual().start(() -> {
                try (var input = process.getInputStream()) { content.writeBytes(input.readNBytes(65537)); }
                catch (IOException ignored) { }
            });
            if (!process.waitFor(15, TimeUnit.SECONDS)) throw isolation();
            reader.join(1000);
            if (reader.isAlive() || process.exitValue() != expected || content.size() > 65536) throw isolation();
            return utf8(content.toByteArray());
        } finally {
            if (!AgentCliProcessProbe.stopTree(process, new LinkedHashMap<>())) throw isolation();
        }
    }
}
