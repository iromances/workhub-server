package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.service.runtime.HostTools;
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
                return new AgentCliLauncher.Prepared(launch.launch(), () -> {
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
}
