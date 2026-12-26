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

    /** 模拟 AIServer 收到的鉴权头：中继转发到上游时用的是哪把密钥。 */
    private final java.util.concurrent.atomic.AtomicReference<String> upstreamAuthorization = new java.util.concurrent.atomic.AtomicReference<>();

    private HttpServer local(AtomicInteger calls) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        server.createContext("/", exchange -> {
            try (exchange) {
                if (exchange.getRequestURI().getPath().endsWith("/chat/completions")) {
                    upstreamAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                }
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

    /**
     * REQ-d3447596：ZCode 通道的上游密钥跟人走。解析出公共或个人密钥时，中继转发给 AIServer 的 Bearer 是这把密钥；
     * 没有解析结果或来源是服务器配置时，沿用个人配置里的 apiKey。CLI 拿到的仍是本轮的临时凭据。密钥全部是合成的。
     */
    @Test void resolvedKeyBecomesTheUpstreamKeyUnlessTheSourceIsTheHostConfig() throws Exception {
        for (var credential : java.util.Arrays.<cn.aslight.workhub.service.ai.ResolvedAiKey>asList(
                new cn.aslight.workhub.service.ai.ResolvedAiKey(cn.aslight.workhub.service.ai.ResolvedAiKey.OWNER, "owner-key-synthetic-7Qb9", "**********7Qb9", 1),
                new cn.aslight.workhub.service.ai.ResolvedAiKey(cn.aslight.workhub.service.ai.ResolvedAiKey.PUBLIC, "public-key-synthetic-P2w9", "**********P2w9", 0),
                new cn.aslight.workhub.service.ai.ResolvedAiKey(cn.aslight.workhub.service.ai.ResolvedAiKey.HOST, null, null, 0),
                null)) {
            // 每个来源各用一套全新的工位目录：本轮目录里的文件只允许新建
            Path turnRoot = Files.createDirectories(root.resolve("case-" + credentialSource(credential)));
            var calls = new AtomicInteger();
            var server = local(calls);
            String upstream = "http://127.0.0.1:" + server.getAddress().getPort();
            try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
                 var relay = new AgentCliRelay(json, () -> { }, upstream + "/mcp?turn=fixture", "internal-key")) {
                var staging = Files.createDirectories(turnRoot.resolve("staging"));
                Files.createDirectories(turnRoot.resolve("turn"));
                Files.write(staging.resolve("provider.json"), json.writeValueAsBytes(Map.of("config",
                        Map.of("providerConfigRules", Map.of("providerRules", List.of(Map.of("providerId", "fixture", "config", Map.of(
                                "access", Map.of("type", "api-key", "apiKey", "host-key-synthetic"),
                                "api", Map.of("type", "openai-chat-completions", "baseUrl", upstream)))))))));
                Files.write(staging.resolve("builtin.json"), json.writeValueAsBytes(Map.of("schemaVersion", 1, "config", Map.of())));
                new AgentCliIsolation(json).prepareZCode(turnRoot, staging, relay, "fixture/mock", "disabled", credential);

                assertEquals(200, send(client, relay.base() + "/chat/completions", relay.key(), "mock"));
                boolean resolvedKey = credential != null && credential.overrides();
                assertEquals("Bearer " + (resolvedKey ? credential.key() : "host-key-synthetic"), upstreamAuthorization.get(),
                        credentialSource(credential));
                String projected = Files.readString(turnRoot.resolve("turn/provider.json"));
                assertTrue(projected.contains(relay.key()), "CLI 拿到的是本轮中继的临时凭据");
                assertFalse(projected.contains("host-key-synthetic"));
                if (resolvedKey) assertFalse(projected.contains(credential.key()), "解析出的密钥也不进 CLI 的配置");
            } finally { server.stop(0); }
        }
    }

    /**
     * REQ-f92878e9：员工在另一台机器上保存的模型带着那台机器的供应商标识。本机没有这个供应商时，
     * 用本机唯一提供该模型的供应商；投影里只有本机的供应商标识、本轮中继凭据和选定的模型。密钥是合成的。
     */
    @Test void modelQualifiedOnAnotherMachineUsesTheOnlyLocalProvider() throws Exception {
        Path turnRoot = Files.createDirectories(root.resolve("case-other-machine"));
        var staging = Files.createDirectories(turnRoot.resolve("staging"));
        Files.createDirectories(turnRoot.resolve("turn"));
        Files.write(staging.resolve("provider.json"), json.writeValueAsBytes(Map.of("config",
                Map.of("providerConfigRules", Map.of("providerRules", List.of(Map.of("providerId", "local-a", "config", Map.of(
                        "access", Map.of("type", "api-key", "apiKey", "host-key-synthetic"),
                        "api", Map.of("type", "anthropic-messages", "baseUrl", "https://aiserver.example.com"),
                        "personalModelIds", List.of("mock")))))))));
        Files.write(staging.resolve("builtin.json"), json.writeValueAsBytes(Map.of("schemaVersion", 1, "config", Map.of())));
        try (var relay = new AgentCliRelay(json, () -> { }, null, null)) {
            new AgentCliIsolation(json).prepareZCode(turnRoot, staging, relay, "remote-provider/Mock", "max",
                    new cn.aslight.workhub.service.ai.ResolvedAiKey(
                            cn.aslight.workhub.service.ai.ResolvedAiKey.PUBLIC, "public-key-synthetic", "**********", 0));
            String projected = Files.readString(turnRoot.resolve("turn/provider.json"));
            assertTrue(projected.contains("\"providerId\":\"local-a\""));
            assertTrue(projected.contains("\"personalModelIds\":[\"mock\"]"));
            assertTrue(projected.contains(relay.key()), "CLI 拿到的是本轮中继的临时凭据");
            assertFalse(projected.contains("remote-provider") || projected.contains("host-key-synthetic")
                    || projected.contains("public-key-synthetic") || projected.contains("aiserver.example.com"));
        }

        // 本机没有、或不止一个供应商提供该模型：显式标识原样进入预检并被拒绝，原因里写明是哪个供应商，不含密钥
        Path unresolved = Files.createDirectories(root.resolve("case-unresolved"));
        var other = Files.createDirectories(unresolved.resolve("staging"));
        Files.createDirectories(unresolved.resolve("turn"));
        Files.write(other.resolve("provider.json"), ("""
                {"config":{"providerConfigRules":{"providerRules":[
                  {"providerId":"vendor-a","config":{"access":{"type":"api-key","apiKey":"host-key-synthetic"},
                    "api":{"type":"anthropic-messages","baseUrl":"https://aiserver.example.com"},"personalModelIds":["mock"]}},
                  {"providerId":"vendor-b","config":{"access":{"type":"api-key","apiKey":"host-key-synthetic"},
                    "api":{"type":"anthropic-messages","baseUrl":"https://aiserver.example.com"},"personalModelIds":["Mock"]}}]}}}
                """).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (var relay = new AgentCliRelay(json, () -> { }, null, null)) {
            var error = assertThrows(IllegalArgumentException.class, () -> new AgentCliIsolation(json).prepareZCode(
                    unresolved, other, relay, "remote-provider/mock", "max", null));
            assertEquals("模型 remote-provider/mock 指向的供应商 remote-provider 不在本机 ZCode 配置的供应商规则里，"
                    + "本机提供 mock 的供应商有（vendor-a、vendor-b），无法确定用哪个", error.getMessage());
        }
    }

    private static String credentialSource(cn.aslight.workhub.service.ai.ResolvedAiKey credential) {
        return credential == null ? "none" : credential.source().toLowerCase();
    }

    private int send(HttpClient client, String url, String token, String model) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("model", model)))).build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
