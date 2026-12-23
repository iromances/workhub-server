package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.service.runtime.HostTools;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.ObjectMapper;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 使用现有 Node 和本地合成端点验证转发协议、并发和双向帧边界。此测试不声称具备 OS 沙箱。 */
@EnabledIfSystemProperty(named = "workhub.test.isolated", matches = "true")
class WindowsAgentBridgeTest {
    @TempDir Path root;
    @Test @Timeout(35)
    void separatesCliAndModelAndMcpStreams() throws Exception {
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
                    input.once('line', async line => {
                      const req = JSON.parse(line);
                      const url = req.url;
                      const run = async path => {
                        const response = await fetch(url+path, {method:'POST',
                             headers:{Authorization:'Bearer '+req.key}, body:JSON.stringify(req.body)});
                        const text = await response.text();
                        if(response.status !== 200 || text !== path+'答'.repeat(30000)) throw Error('unexpected');
                      };
                      await Promise.all([run('/chat/completions'), run('/mcp')]);
                      console.log(JSON.stringify({ok:req.body.data.length}));
                    });
                    """).directory(root.toFile());
            var env = builder.environment();
            env.keySet().removeIf(k -> !k.equalsIgnoreCase("SystemRoot") && !k.equalsIgnoreCase("WINDIR"));
            env.put("HOME", root.toString());
            env.put("USERPROFILE", root.toString());
            var process = new WindowsAgentBridge(builder.start(), relay.port());
            try {
                var line = new ObjectMapper().writeValueAsString(java.util.Map.of("url", relay.base(), "key", relay.key(),
                        "body", java.util.Map.of("model", "fixture", "data", "测".repeat(42000))));
                process.getOutputStream().write((line + "\n").getBytes(UTF_8));
                var reply = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8)).readLine();
                process.getOutputStream().close();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue(), () -> {
                    try { return new String(process.getErrorStream().readNBytes(1000), UTF_8); }
                    catch (IOException ex) { return "通信中断"; }
                });
                assertEquals("{\"ok\":42000}", reply);
                assertEquals(2, calls.get());
                assertEquals(4, auth.get());
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        } finally { server.stop(0); }
    }
}
