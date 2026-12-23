package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.service.runtime.HostTools;
import cn.aslight.workhub.service.ai.ChatConversation;
import cn.aslight.workhub.service.ai.CliTaskLaunch;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.*;
import java.util.List;

/** 仅用于回环模型集成测试。正式启动路径没有此模块，不输出路径、错误正文或协议内容。 */
final class WindowsSyntheticTrace {
    private WindowsSyntheticTrace() {}

    static AgentCliLauncher launcher(ObjectMapper json) {
        var delegate = new AgentCliIsolation(json);
        if (!HostTools.windows()) return delegate;
        return (protocol, provider, context, turn, resume, message, mcp, key, listener) -> {
            var launch = delegate.prepare(protocol, provider, context, turn, resume, message, mcp, key, listener);
            var root = turn.root();
            try {
                var module = root.resolve("runtime/synthetic-trace.cjs");
                try (var input = WindowsSyntheticTrace.class.getResourceAsStream("/agent/synthetic-trace.cjs")) {
                    Files.copy(java.util.Objects.requireNonNull(input), module);
                }
                launch.launch().builder().command().addAll(1, List.of("--require", module.toString()));
                var client = new CliTaskLaunch(launch.launch().builder(),
                        new Probe((ChatConversation) launch.launch().conversation()));
                return new AgentCliLauncher.Prepared(client, () -> {
                    launch.close();
                    try {
                        var data = AgentMemoryFiles.read(root, root.resolve("tmp/probe.tags"), 1024);
                        String tags = AgentMemoryFiles.utf8(data);
                        if (tags.matches("[A-Z_0-9,]{1,1024}")) System.out.println("SYNTHETIC_CLI tags=" + tags);
                    } catch (RuntimeException ex) {
                        System.out.println("SYNTHETIC_CLI no marker");
                    }
                }, launch.starter());
            } catch (IOException | RuntimeException ex) {
                launch.close();
                throw ex;
            }
        };
    }

    private record Probe(ChatConversation source) implements ChatConversation {
        public void start(java.io.OutputStream input) throws IOException {
            try { source.start(input); }
            catch (IOException | RuntimeException e) { trace("start", e); throw e; }
        }
        public String accept(tools.jackson.databind.JsonNode event) throws IOException {
            if (event.has("error")) {
                String method = event.path("id").asText("");
                if (!List.of("wh-create", "wh-resume", "wh-mcp", "wh-subscribe", "wh-send").contains(method)) {
                    method = "other";
                }
                var code = event.path("error").path("code");
                String message = event.path("error").toString().toUpperCase(java.util.Locale.ROOT);
                var labels = List.of("EACCES", "EPERM", "UNKNOWN", "EADDRINUSE", "ENOENT", "EINVAL", "ENOTSUP",
                        "TIMEOUT", "TIMED OUT", "SOCKET", "PIPE", "WORKER", "THREAD", "TERMINATED", "EXIT",
                        "INITIALIZE", "WORKSPACE", "SESSION", "PROJECT", "APPDATA", "DIRECTORY", "LSTAT", "REALPATH",
                        "MKDIR", "FS.", "PATH", "SQLITE", "DATABASE", "CREATE", "MODEL", "PROVIDER", "PERMISSION",
                        "ACCESS", "OPEN", "AUTH", "DENIED", "CANNOT FIND", "MISSING", "NOT FOUND", "CONFIG",
                        "STORAGE", "FILE", "MEMORY", "BUSY", "LOCK", "UNAVAILABLE", "READ", "WRITE", "MODULE",
                        "BIND", "MCP", "UNDEFINED", "FUNCTION", "NATIVE", "LISTEN", "REQUEST", "UNSUPPORTED");
                System.out.println("SYNTHETIC_PROTOCOL method=" + method + " code="
                        + (code.isIntegralNumber() ? code.asInt() : "other")
                        + " tags=" + labels.stream().filter(message::contains).toList());
            }
            try { return source.accept(event); }
            catch (IOException | RuntimeException e) { trace("accept", e); throw e; }
        }
        public String sessionId() { return source.sessionId(); }
        public String resultText() { return source.resultText(); }
        public boolean resumeFailed() { return source.resumeFailed(); }
        public boolean unlimitedResultMessages() { return source.unlimitedResultMessages(); }

        private void trace(String stage, Exception e) {
            var lines = java.util.Arrays.stream(e.getStackTrace())
                    .filter(f -> f.getClassName().endsWith(".ZCodeChatConversation"))
                    .map(StackTraceElement::getLineNumber).limit(5).toList();
            System.out.println("SYNTHETIC_PROTOCOL stage=" + stage + " type=" + e.getClass().getSimpleName()
                    + " lines=" + lines);
        }
    }
}
