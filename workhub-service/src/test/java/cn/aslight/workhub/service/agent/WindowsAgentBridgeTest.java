package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.service.runtime.HostTools;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 使用现有 Node 和本地合成端点验证转发协议、并发、私有 IPC 和双向帧边界。 */
@EnabledIfSystemProperty(named = "workhub.test.isolated", matches = "true")
class WindowsAgentBridgeTest {
    @TempDir Path root;
    @Test @Timeout(35)
    void separatesCliAndModelAndMcpStreams() throws Exception {
        verify(false);
    }

    @Test @Timeout(95) @EnabledOnOs(OS.WINDOWS)
    void isolatedClientForwardsModelAndMcp() throws Exception {
        verify(true);
    }

    private void verify(boolean confined) throws Exception {
        var calls = new AtomicInteger();
        var auth = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                calls.incrementAndGet();
                String url = exchange.getRequestURI().getPath();
                if (!("Bearer " + (url.equals("/mcp") ? "mcp-test" : "model-test")).equals(
                        exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                byte[] data = (url + "答".repeat(30000)).getBytes(UTF_8);
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(data);
            }
        });
        server.start();
        var base = "http://127.0.0.1:" + server.getAddress().getPort();
        try (var relay = new AgentCliRelay(new ObjectMapper(), auth::incrementAndGet, base + "/mcp", "mcp-test")) {
            relay.bind(new AgentCliRelay.Upstream(base, "model-test", "fixture", "/chat/completions"));
            var bridge = Files.write(root.resolve("bridge.cjs"), WindowsAgentBridge.module(relay.port()));
            var builder = new ProcessBuilder(HostTools.executable("node"), "--require", bridge.toString(), "-e", """
                    const input = require('node:readline').createInterface({input:process.stdin});
                    const net = require('node:net');
                    const ipc = async () => {
                      if (process.platform !== 'win32') return;
                      const prefix = '\\\\\\\\.\\\\pipe\\\\';
                      const path = prefix + 'wh-test-' + require('node:crypto').randomUUID();
                      const endpoint = net.createServer(s => s.end('local-only'));
                      endpoint.listen(path);
                      await require('node:events').once(endpoint, 'listening');
                      try {
                        if (!endpoint.address().startsWith(prefix+'LOCAL\\\\wh-')) throw Error('IPC_NAMESPACE');
                        const client = net.connect({path});
                        let result = '';
                        for await (const data of client) result += data;
                        if (result !== 'local-only') throw Error('IPC_REPLY');
                      } finally {
                        endpoint.close();
                      }
                    };
                    input.once('line', async line => {
                      const req = JSON.parse(line);
                      const run = async (req, path) => {
                        const response = await fetch(req.url+path, {method:'POST',
                             headers:{Authorization:'Bearer '+req.key}, body:JSON.stringify(req.body)});
                        const text = await response.text();
                        if(response.status !== 200 || text !== path+'答'.repeat(30000)) throw Error('unexpected');
                      };
                      try {
                        await ipc();
                        const worker = new (require('node:worker_threads').Worker)(
                            `(${run})(require('node:worker_threads').workerData, '/mcp')`,
                            {eval:true, workerData:req});
                        const [status] = await Promise.all([
                            require('node:events').once(worker, 'exit'), run(req, '/chat/completions')
                        ]);
                        if (status[0] !== 0) throw Error('unexpected');
                      } catch (error) {
                        const tag = ['IPC_REPLY','IPC_NAMESPACE','unexpected'].includes(error.message)
                            ? error.message : ['EPIPE','EADDRINUSE','ENOENT','EACCES','EINVAL','ECONNRESET',
                               'EPERM','ECONNREFUSED','EIO','ENOTSUP'].includes(error.code) ? error.code : 'OTHER';
                        console.log('PROBE_' + tag);
                        process.exitCode = 1;
                        return;
                      }
                      console.log(JSON.stringify({ok:req.body.data.length}));
                    });
                    """).directory(root.toFile());
            var env = builder.environment();
            env.keySet().removeIf(k -> !k.equalsIgnoreCase("SystemRoot") && !k.equalsIgnoreCase("WINDIR"));
            env.put("HOME", root.toString());
            env.put("USERPROFILE", root.toString());
            Process nativeProcess;
            if (confined) {
                Path turn = root.toRealPath().resolve(".agent-turns/employee").resolve(java.util.UUID.randomUUID().toString());
                for (String folder : java.util.List.of("work", "runtime", "tmp", "home", "storage", "turn/logs")) {
                    Files.createDirectories(turn.resolve(folder));
                }
                var node = Files.copy(Path.of(HostTools.executable("node")), turn.resolve("runtime/node.exe"));
                builder.command().set(0, node.toString());
                builder.command().set(2, Files.copy(bridge, turn.resolve("runtime/bridge.cjs")).toString());
                builder.command().addAll(1, java.util.List.of("--require", WindowsZCodeSandbox.projectStdio(turn).toString()));
                builder.directory(turn.resolve("work").toFile());
                WindowsZCodeSandbox.configureEnvironment(builder, turn);
                WindowsAgentProcess.verify(builder, turn);
                nativeProcess = WindowsAgentProcess.start(builder, turn, true);
            } else nativeProcess = builder.start();
            var process = new WindowsAgentBridge(nativeProcess, relay.port());
            var deadline = Thread.ofVirtual().start(() -> {
                try {
                    if (!process.waitFor(40, TimeUnit.SECONDS)) process.destroyForcibly();
                } catch (InterruptedException ignored) { }
            });
            try {
                var line = new ObjectMapper().writeValueAsString(java.util.Map.of("url", relay.base(), "key", relay.key(),
                        "body", java.util.Map.of("model", "fixture", "data", "测".repeat(42000))));
                process.getOutputStream().write((line + "\n").getBytes(UTF_8));
                var reply = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8)).readLine();
                process.getOutputStream().close();
                if (reply != null && reply.matches("PROBE_[A-Za-z_]{1,32}")) fail(reply);
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue(), () -> {
                    if (nativeProcess instanceof WindowsAgentProcess windows) return "probe=" + windows.diagnosticTags();
                    return "合成模型或 MCP 通信未完成";
                });
                assertEquals("{\"ok\":42000}", reply);
                assertEquals(2, calls.get());
                assertEquals(4, auth.get());
            } finally {
                deadline.interrupt();
                if (process.isAlive()) process.destroyForcibly();
                if (confined) assertTrue(AgentCliProcessProbe.stopTree(process, new java.util.LinkedHashMap<>()));
            }
        } finally { server.stop(0); }
    }
}
