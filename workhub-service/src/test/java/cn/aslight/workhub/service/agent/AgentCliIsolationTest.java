package cn.aslight.workhub.service.agent;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class AgentCliIsolationTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();

    @Test void slowWindowsHelpStillRequiresSuccessfulExitAndJobCleanup() throws Exception {
        for (String mode : List.of("slow", "timeout", "failed", "missingProtocol", "notReclaimed")) {
            var process = org.mockito.Mockito.mock(WindowsAgentProcess.class);
            var text = mode.equals("missingProtocol") ? "usage" : "app-server";
            org.mockito.Mockito.when(process.getInputStream()).thenReturn(
                    new java.io.ByteArrayInputStream(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            org.mockito.Mockito.when(process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS)).thenReturn(!mode.equals("timeout"));
            org.mockito.Mockito.when(process.exitValue()).thenReturn(mode.equals("failed") ? 1 : 0);
            org.mockito.Mockito.when(process.confirmedStopped()).thenReturn(!mode.equals("notReclaimed"));
            if (mode.equals("timeout")) org.mockito.Mockito.when(process.isAlive()).thenReturn(true, false);
            long begin = System.nanoTime() - java.util.concurrent.TimeUnit.SECONDS.toNanos(38);
            if (mode.equals("slow")) {
                WindowsZCodeSandbox.verifyHelp(process, begin);
            } else {
                var ex = assertThrows(AgentMemoryException.class, () -> WindowsZCodeSandbox.verifyHelp(process, begin), mode);
                assertEquals("ISOLATION_UNAVAILABLE", ex.code());
            }
            org.mockito.Mockito.verify(process).confirmedStopped();
            if (mode.equals("timeout")) org.mockito.Mockito.verify(process).destroy();
        }
    }

    @Test @EnabledOnOs(OS.MAC)
    void processCanOnlyReadOneTurnAndReachItsAssignedPort() throws Exception {
        Path turn = Files.createDirectories(root.resolve(".agent-turns/agent/turn1")).toRealPath();
        for (String folder : List.of("work", "home", "tmp", "storage", "turn")) Files.createDirectory(turn.resolve(folder));
        var other = Files.writeString(Files.createDirectories(root.resolve(".agent-turns/agent/turn2")).resolve("secret"), "OTHER");
        var archive = Files.writeString(Files.createDirectories(root.resolve(".memory-store/agent")).resolve("secret"), "ARCHIVE");
        var own = Files.writeString(turn.resolve("work/fixture"), "OWN");
        var link = Files.createSymbolicLink(turn.resolve("work/link"), archive);
        var calls = new AtomicInteger();
        var allowed = local(calls);
        var forbidden = local(calls);
        try {
            var sandbox = new AgentCliSandbox(turn, List.of("/usr/bin/curl"), allowed.getAddress().getPort());
            sandbox.verify();
            for (Path path : List.of(other, archive, link, own)) {
                var builder = sandbox.restrict(new ProcessBuilder("/bin/cat", path.toRealPath(LinkOption.NOFOLLOW_LINKS).toString()), Map.of());
                var process = builder.start();
                String text = new String(process.getInputStream().readAllBytes());
                assertEquals(path == own ? 0 : 1, process.waitFor());
                assertEquals(path == own ? "OWN" : "", text);
                assertEquals(turn.resolve("home").toString(), builder.environment().get("HOME"));
                assertFalse(builder.environment().containsKey("SSH_AUTH_SOCK"));
            }
            for (var target : List.of(allowed, forbidden)) {
                var proc = sandbox.restrict(new ProcessBuilder("/usr/bin/curl", "--noproxy", "*", "-sS", "--max-time", "2",
                        "http://127.0.0.1:" + target.getAddress().getPort() + "/"), Map.of()).start();
                int code = proc.waitFor();
                String error = new String(proc.getErrorStream().readAllBytes());
                assertEquals(target == allowed, code == 0, "退出码 " + code + " " + error);
            }
            assertEquals(1, calls.get());
        } finally {
            forbidden.stop(0);
            allowed.stop(0);
        }
    }

    private HttpServer local(AtomicInteger calls) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        server.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write("OK".getBytes());
            }
        });
        server.start();
        return server;
    }

    @Test void perAttemptRelayDeniesWrongModelAndRevocationAndHidesCredentials() throws Exception {
        var live = new AtomicBoolean(true);
        var calls = new AtomicInteger();
        var server = local(calls);
        String upstream = "http://127.0.0.1:" + server.getAddress().getPort();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
             var relay = new AgentCliRelay(json, () -> { if (!live.get()) throw AgentMemoryException.denied(); },
                     upstream + "/mcp?turn=fixture", "internal-key")) {
            var config = Map.of("providerId", "fixture", "config", Map.of(
                    "access", Map.of("type", "api-key", "apiKey", "synthetic-key"),
                    "api", Map.of("type", "openai-chat-completions", "baseUrl", upstream)));
            var staging = Files.createDirectories(root.resolve("staging"));
            Files.createDirectories(root.resolve("turn"));
            Files.write(staging.resolve("provider.json"), json.writeValueAsBytes(Map.of("config",
                    Map.of("providerConfigRules", Map.of("providerRules", List.of(config))))));
            Files.write(staging.resolve("builtin.json"), json.writeValueAsBytes(Map.of("schemaVersion", 1, "config", Map.of())));
            new AgentCliIsolation(json).prepareZCode(root, staging, relay, "fixture/mock", "disabled");
            String projected = Files.readString(root.resolve("turn/provider.json"));
            assertTrue(projected.contains(relay.key()));
            assertFalse(projected.contains("synthetic-key") || projected.contains("internal-key") || projected.contains(upstream));
            // 客户端会比较 JSON.stringify 结果并尝试原地迁移，按字符串核对只读配置的字段顺序。
            String expected = """
                    {"schemaVersion":1,"config":{"providerConfigRules":{"providerRules":[{"providerId":"fixture",\
                    "providerName":"fixture","config":{"group":"standard-personal","access":{"type":"api-key","apiKey":"KEY"},\
                    "api":{"type":"openai-chat-completions","baseUrl":"BASE"},"personalModelIds":["mock"]}}]},\
                    "modelConfigRules":{"providerModelRules":[],"manualProviderModelRules":[]},\
                    "defaultModelSelection":{"providerId":"fixture","modelId":"mock","options":{"reasoningLevel":"disabled"}}}}
                    """;
            assertEquals(expected.strip(), projected.replace(relay.key(), "KEY").replace(relay.base(), "BASE"));
            assertFalse(relay.mcpUrl().contains("turn="));
            assertEquals(200, send(client, relay.base() + "/chat/completions", relay.key(), "mock"));
            assertEquals(200, send(client, relay.mcpUrl(), relay.key(), "mock"));
            assertEquals(403, send(client, relay.base() + "/chat/completions", "unrelated", "mock"));
            assertEquals(403, send(client, relay.base() + "/chat/completions", relay.key(), "other"));
            assertEquals(403, send(client, relay.base() + "/other", relay.key(), "mock"));
            live.set(false);
            assertEquals(403, send(client, relay.mcpUrl(), relay.key(), "mock"));
            assertEquals(403, send(client, relay.base() + "/chat/completions", relay.key(), "mock"));
            assertEquals(2, calls.get());
        } finally { server.stop(0); }
    }

    private int send(HttpClient client, String url, String token, String model) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("model", model)))).build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
