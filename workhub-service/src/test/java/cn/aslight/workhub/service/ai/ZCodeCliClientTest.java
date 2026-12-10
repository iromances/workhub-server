package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ZCodeCliClientTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final ZCodeCliClient client = new ZCodeCliClient(json);

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"0.17.9", "0.18.0", "1.0.0"})
    void preflightAcceptsConfiguredVersionWithAppServer(String version) throws Exception {
        assertDoesNotThrow(() -> client.preflight(preflightProvider("zcode " + version + "\nCommands:\n  app-server Run stdio server", 0)));
    }

    @Test void preflightRejectsMissingCommandEvenWhenMentionedInHelp() throws Exception {
        var error = assertThrows(IllegalArgumentException.class,
                () -> client.preflight(preflightProvider("zcode 0.18.0\nNo app-server support\n  app-server-old Legacy command", 0)));
        assertTrue(error.getMessage().contains("未提供 app-server 命令"));
    }

    @Test void preflightRejectsNonzeroExitDespiteAppServerHelp() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> client.preflight(preflightProvider("zcode 0.18.0\n  app-server Run stdio server", 1)));
    }

    private AiProviderConfigEntity preflightProvider(String help, int exitCode) throws Exception {
        Path executable = directory.resolve("zcode-fixture");
        Files.writeString(executable, "#!/bin/sh\ncat <<'HELP'\n" + help + "\nHELP\nexit " + exitCode + "\n");
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
        var provider = new AiProviderConfigEntity();
        provider.setCliCommand(executable.toString());
        return provider;
    }

    private AiProviderConfigEntity provider() throws Exception {
        var provider = new AiProviderConfigEntity(); provider.setCliType("ZCODE"); provider.setChannelType("CLI");
        provider.setCliCommand("/usr/bin/true"); provider.setDefaultModel("custom/glm-4.6"); provider.setDefaultReasoningLevel("enabled"); provider.setDefaultSpeedMode("STANDARD");
        Path config = directory.resolve("source.json");
        Files.writeString(config, "{\"schemaVersion\":1,\"config\":{\"providerConfigRules\":{},\"apiKey\":\"test-secret\"}}");
        provider.setCliBuiltinConfigPath(config.toString()); provider.setCliPersonalConfigPath(config.toString());
        return provider;
    }
    @Test void launchIsPrivateAndDoesNotImportHostMcpSkillsOrShellSecrets() throws Exception {
        var provider = provider(); Path run = Files.createDirectory(directory.resolve("run"));
        var launch = client.prepare(provider, provider.getDefaultModel(), "enabled", run, run.resolve("result.json"), "task", List.of(), null, null);
        var command = launch.builder().command(); var environment = launch.builder().environment();
        assertEquals(List.of("/usr/bin/true", "app-server", "--stdio", "--cwd", run.resolve("work").toString()), command);
        assertFalse(String.join(" ", command).contains("test-secret"));
        assertEquals(run.resolve("profile").toString(), environment.get("HOME"));
        assertEquals(run.resolve("profile").toString(), environment.get("ZCODE_DATA_BASE_DIR"));
        assertFalse(environment.containsKey("NODE_OPTIONS"));
        assertFalse(json.readTree(Files.readString(run.resolve("profile/.zcode/cli/config.json"))).path("plugins").path("enabled").asBoolean());
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(run.resolve("provider.json")));
        assertEquals(Files.readString(directory.resolve("source.json")), Files.readString(run.resolve("provider.json")));
    }
    @Test void shellExpressionsAndUnknownCliTypesCannotSelectCodex() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> ZCodeCliClient.executable("node; echo secret"));
        assertThrows(IllegalArgumentException.class, () -> AiCliType.resolve(null, "unrelated-cli"));
        assertEquals("ZCODE", AiCliType.resolve(null, "/opt/ZCode/zcode.cjs"));
        var provider = provider(); assertTrue(AiCliType.is(provider, "ZCODE")); assertFalse(AiCliType.is(provider, "CODEX"));
    }
    @Test void agentKeepsNativeHomeAndConfigWhileAddingTaskMcp() throws Exception {
        var provider = provider(); Path run = Files.createDirectory(directory.resolve("agent"));
        var launch = client.prepareAgent(provider, provider.getDefaultModel(), "enabled", run, run.resolve("result.json"),
                "task", "http://localhost/mcp", "fixture-token", "{\"type\":\"object\"}");
        assertEquals(System.getenv("HOME"), launch.builder().environment().get("HOME"));
        assertFalse(Files.exists(run.resolve("profile")));
        assertFalse(launch.builder().environment().containsKey("ZCODE_MAX_TOOL_CONCURRENCY"));
        assertFalse(launch.builder().environment().containsKey("ZCODE_DATA_BASE_DIR"));
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(run.resolve("provider.json")));
        var sent = new java.io.ByteArrayOutputStream(); launch.conversation().start(sent);
        var params = json.readTree(sent.toString()).path("params");
        assertFalse(params.has("toolAllowlist"));
        assertEquals("workhub_task", params.path("mcpServers").get(0).path("name").asText());
        assertEquals("yolo", params.path("mode").asText());
    }
    @Test void authenticationAndDeviceStateArePrivateCopiesAndSourceIsUnchanged() throws Exception {
        var provider = provider(); Path run = Files.createDirectory(directory.resolve("run"));
        Path source = directory.resolve("credentials.json");
        Files.writeString(source, "{\"oauth:bigmodel:access_token\":\"fixture-only\"}");
        Files.writeString(directory.resolve("telemetry-state.json"), "{\"deviceMid\":\"fixture-device\"}");
        var launch = client.prepare(provider, provider.getDefaultModel(), "enabled", run, run.resolve("result.json"), "task", List.of(), null, null);
        Path credentials = run.resolve("profile/.zcode/v2/credentials.json");
        assertEquals(Files.readString(source), Files.readString(credentials));
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(credentials));
        assertEquals(run.resolve("profile").toString(), launch.builder().environment().get("ZCODE_DATA_BASE_DIR"));
        Files.writeString(credentials, "{\"refreshed\":\"fixture-only\"}");
        assertFalse(Files.readString(source).contains("refreshed"));
        assertEquals("fixture-device", json.readTree(Files.readString(run.resolve("profile/.zcode/v2/telemetry-state.json"))).path("deviceMid").asText());
    }

    @Test void malformedCredentialStateDoesNotExposeItsContents() throws Exception {
        var provider = provider(); Path run = Files.createDirectory(directory.resolve("run"));
        Files.writeString(directory.resolve("credentials.json"), "{a-secret-value-not-to-log");
        var error = assertThrows(IllegalArgumentException.class, () -> client.prepare(provider, provider.getDefaultModel(), "enabled", run, run.resolve("result.json"), "task", List.of(), null, null));
        assertFalse(error.getMessage().contains("a-secret-value")); assertNull(error.getCause());
    }
    @Test void modelAndReasoningAreExplicitAndSpeedDoesNotClaimUnsupportedModes() throws Exception {
        var provider = provider(); AiCliType.validate(provider);
        assertThrows(IllegalArgumentException.class, () -> AiCliType.selection("glm-4.6", "enabled"));
        assertThrows(IllegalArgumentException.class, () -> AiCliType.selection("provider/glm-4.6$high", "enabled"));
        assertThrows(IllegalArgumentException.class, () -> AiCliType.selection("provider/glm-4.6", ""));
        provider.setDefaultSpeedMode("FAST"); assertThrows(IllegalArgumentException.class, () -> AiCliType.validate(provider));
    }
    @Test void saveTimeCheckAcceptsBareModelWhileProtocolSelectionStillNeedsProvider() {
        assertDoesNotThrow(() -> AiCliType.requireSelection("glm-5.3", "high"));
        assertThrows(IllegalArgumentException.class, () -> AiCliType.selection("glm-5.3", "high"));
        assertThrows(IllegalArgumentException.class, () -> AiCliType.requireSelection("/glm-5.3", "high"));
        assertThrows(IllegalArgumentException.class, () -> AiCliType.requireSelection("current/", "high"));
        assertThrows(IllegalArgumentException.class, () -> AiCliType.requireSelection("glm-5.3", " "));
    }

    private static final String LOCAL_MODELS = """
            {"schemaVersion":1,"config":{
              "providerConfigRules":{"providerRules":[{"providerId":"legacy","config":{"personalModelIds":["GLM-4.6"]}}]},
              "modelConfigRules":{"providerModelRules":[
                {"providerId":"current","modelId":"GLM-4.6","config":{"enabled":true}},
                {"providerId":"retired","modelId":"glm-4.6","config":{"enabled":false}},
                {"providerId":"current","modelId":"glm-4.7","config":{"enabled":true}}],
                "manualProviderModelRules":[{"providerId":"manual","modelId":"glm-4.8","config":{"enabled":true}}]}}}
            """;
    @Test void bareModelIsQualifiedByLocalProvidersIgnoringCaseAndDisabledRules() throws Exception {
        var selection = AiCliType.selection("GLM-4.7", "enabled", json.readTree(LOCAL_MODELS));
        assertEquals("current", selection.get("providerId")); assertEquals("glm-4.7", selection.get("modelId"));
        assertEquals("enabled", ((Map<?, ?>) selection.get("options")).get("reasoningLevel"));
        var manual = AiCliType.selection("glm-4.8", "enabled", json.readTree(LOCAL_MODELS));
        assertEquals("manual", manual.get("providerId"));
    }
    @Test void bareModelMustBeOfferedByExactlyOneLocalProvider() {
        var personal = json.readTree(LOCAL_MODELS);
        var ambiguous = assertThrows(IllegalArgumentException.class, () -> AiCliType.selection("glm-4.6", "enabled", personal));
        assertTrue(ambiguous.getMessage().contains("legacy") && ambiguous.getMessage().contains("current")
                && ambiguous.getMessage().contains("请写全 Provider/Model"), ambiguous.getMessage());
        assertFalse(ambiguous.getMessage().contains("retired"), "停用的模型规则不参与");
        var unknown = assertThrows(IllegalArgumentException.class, () -> AiCliType.selection("glm-9.9", "enabled", personal));
        assertTrue(unknown.getMessage().contains("不在本机 ZCode 配置中") && unknown.getMessage().contains("current/glm-4.7")
                && unknown.getMessage().contains("manual/glm-4.8"), unknown.getMessage());
        assertThrows(IllegalArgumentException.class, () -> AiCliType.selection("glm-4.6", "enabled", null));
    }
    @Test void explicitProviderModelIsNotRequalified() throws Exception {
        assertEquals("custom", AiCliType.selection("custom/glm-4.6", "enabled", json.readTree(LOCAL_MODELS)).get("providerId"));
    }

    /** Windows 只认 .exe 且不校验内容；类 Unix 需要可执行位。 */
    private Path fixture;
    private Path fixtureProgram() throws Exception {
        if (fixture == null) {
            fixture = Files.createFile(directory.resolve(cn.aslight.workhub.service.runtime.HostTools.windows() ? "fixture.exe" : "fixture"));
            if (!cn.aslight.workhub.service.runtime.HostTools.windows()) Files.setPosixFilePermissions(fixture, PosixFilePermissions.fromString("rwx------"));
        }
        return fixture;
    }
    private Path installedScript(String name) throws Exception {
        Path script = directory.resolve(name).resolve("resources/glm/zcode.cjs");
        Files.createDirectories(script.getParent()); Files.writeString(script, "// fixture");
        return script;
    }
    @Test void blankOrZcodeCommandStartsTheInstallationLocatedOnThisMachine() throws Exception {
        Path install = directory.resolve("ZCode");
        Path script = installedScript("ZCode");
        Path builtin = install.resolve("resources/config/provider/zcode-builtin.json");
        Files.createDirectories(builtin.getParent());
        Files.writeString(builtin, "{\"schemaVersion\":1,\"config\":{\"providerConfigRules\":{}}}");
        var local = new ZCodeCliClient(json, new ZCodeLocator(true, directory, () -> null, () -> null, () -> List.of(install.toString())));
        String runtime = fixtureProgram().toString();
        for (String command : Arrays.asList(null, " ", "zcode", "ZCode.CJS")) {
            var provider = provider(); provider.setCliCommand(command); provider.setCliRuntimeCommand(runtime);
            provider.setCliBuiltinConfigPath(null);
            Path run = Files.createTempDirectory(directory, "run");
            var launch = local.prepare(provider, provider.getDefaultModel(), "enabled", run, run.resolve("result.json"), "task", List.of(), null, null);
            assertEquals(List.of(runtime, script.toString(), "app-server", "--stdio", "--cwd", run.resolve("work").toString()), launch.builder().command());
            assertEquals(Files.readString(builtin), Files.readString(run.resolve("builtin.json")));
        }
    }
    @Test void blankRuntimeUsesTheLocalEnvironmentBeforePathNode() throws Exception {
        Path script = installedScript("ZCode");
        Files.createDirectories(script.getParent().getParent().resolve("config/provider"));
        Files.writeString(script.getParent().getParent().resolve("config/provider/zcode-builtin.json"), "{\"schemaVersion\":1,\"config\":{\"providerConfigRules\":{}}}");
        String runtime = fixtureProgram().toString();
        var local = new ZCodeCliClient(json, new ZCodeLocator(true, directory, () -> null, () -> runtime, () -> List.of(directory.resolve("ZCode").toString())));
        for (String configured : Arrays.asList(null, " ")) {
            var provider = provider(); provider.setCliCommand("zcode"); provider.setCliRuntimeCommand(configured);
            Path run = Files.createTempDirectory(directory, "run");
            var launch = local.prepare(provider, provider.getDefaultModel(), "enabled", run, run.resolve("result.json"), "task", List.of(), null, null);
            assertEquals(List.of(runtime, script.toString(), "app-server", "--stdio", "--cwd", run.resolve("work").toString()), launch.builder().command());
        }
        var explicit = provider(); explicit.setCliCommand("zcode"); explicit.setCliRuntimeCommand(fixtureProgram().toString());
        Path run = Files.createTempDirectory(directory, "run");
        assertEquals(explicit.getCliRuntimeCommand(), new ZCodeCliClient(json, new ZCodeLocator(true, directory, () -> null,
                () -> "missing-node-should-not-be-used", () -> List.of(directory.resolve("ZCode").toString())))
                .prepare(explicit, explicit.getDefaultModel(), "enabled", run, run.resolve("result.json"), "task", List.of(), null, null)
                .builder().command().getFirst());
    }
    @Test void explicitScriptPathIsUsedAsConfiguredWithoutLocalLocation() throws Exception {
        Path script = installedScript("explicit");
        var configured = new ZCodeCliClient(json, new ZCodeLocator(true, directory, () -> null, () -> null,
                () -> { throw new AssertionError("显式配置了脚本路径时不应定位本机安装"); }));
        var provider = provider(); provider.setCliCommand(script.toString()); provider.setCliRuntimeCommand(fixtureProgram().toString());
        Path run = Files.createTempDirectory(directory, "run");
        var launch = configured.prepare(provider, provider.getDefaultModel(), "enabled", run, run.resolve("result.json"), "task", List.of(), null, null);
        assertEquals(List.of(provider.getCliRuntimeCommand(), script.toString(), "app-server", "--stdio", "--cwd", run.resolve("work").toString()), launch.builder().command());
        provider.setCliCommand("resources/glm/zcode.cjs");
        assertEquals("ZCode 配置及 CJS 文件需使用绝对路径",
                assertThrows(IllegalArgumentException.class, () -> configured.prepare(provider, provider.getDefaultModel(), "enabled",
                        Files.createTempDirectory(directory, "run"), run.resolve("result.json"), "task", List.of(), null, null)).getMessage());
    }
    @Test void launchResolvesBareModelFromThePersonalConfigItCopies() throws Exception {
        var provider = provider(); provider.setCliCommand(fixtureProgram().toString());
        Path personal = directory.resolve("personal.json");
        Files.writeString(personal, LOCAL_MODELS.replace("{\"providerId\":\"legacy\",\"config\":{\"personalModelIds\":[\"GLM-4.6\"]}}", ""));
        provider.setCliPersonalConfigPath(personal.toString());
        Path run = Files.createTempDirectory(directory, "run");
        var launch = client.prepare(provider, "glm-4.6", "enabled", run, run.resolve("result.json"), "task", List.of(), null, null);
        var sent = new java.io.ByteArrayOutputStream(); launch.conversation().start(sent);
        var model = json.readTree(sent.toString()).path("params").path("model");
        assertEquals("current", model.path("providerId").asText()); assertEquals("GLM-4.6", model.path("modelId").asText());
        assertEquals(Files.readString(personal), Files.readString(run.resolve("provider.json")));
    }
    /** 仓库没有加载完整容器的测试；多构造器时容器必须选中标注的公开构造器，否则应用无法启动。 */
    @Test void springContainerUsesTheAnnotatedConstructorDespiteTheTestSeam() {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
            context.register(ZCodeCliClient.class);
            context.refresh();
            assertNotNull(context.getBean(ZCodeCliClient.class));
        }
    }
    @Test void chatAndAgentLaunchesResolveBareModelFromTheLocalPersonalConfig() throws Exception {
        Path personal = directory.resolve("personal.json");
        Files.writeString(personal, LOCAL_MODELS.replace("{\"providerId\":\"legacy\",\"config\":{\"personalModelIds\":[\"GLM-4.6\"]}}", ""));
        Path runtime = fixtureProgram();
        for (boolean agent : List.of(true, false)) {
            var provider = provider(); provider.setCliCommand(runtime.toString()); provider.setCliPersonalConfigPath(personal.toString());
            Path run = Files.createTempDirectory(directory, agent ? "agent" : "chat");
            var launch = agent
                    ? client.prepareAgent(provider, "glm-4.6", "enabled", run, run.resolve("result.json"), "task", "http://localhost/mcp", "fixture-token", "{\"type\":\"object\"}")
                    : client.prepareChat(provider, "glm-4.6", "enabled", run, Files.createDirectory(run.resolve("turn")), null, "message", null, null, null);
            assertEquals(List.of(runtime.toString(), "app-server", "--stdio", "--cwd", run.resolve("work").toString()), launch.builder().command());
            var sent = new java.io.ByteArrayOutputStream(); launch.conversation().start(sent);
            var model = json.readTree(sent.toString()).path("params").path("model");
            assertEquals("current", model.path("providerId").asText()); assertEquals("GLM-4.6", model.path("modelId").asText());
        }
    }
    @Test void sourceSymlinkIsRejectedBeforeCredentialsCanBeCopied() throws Exception {
        var provider = provider(); Path link = directory.resolve("link.json"); Files.createSymbolicLink(link, directory.resolve("source.json"));
        provider.setCliPersonalConfigPath(link.toString()); Path run = Files.createDirectory(directory.resolve("run"));
        assertThrows(IllegalArgumentException.class, () -> client.prepare(provider, provider.getDefaultModel(), "enabled", run, run.resolve("result.json"), "task", List.of(), null, null));
        assertFalse(Files.exists(run.resolve("provider.json")));
    }
    @Test void protocolReaderRejectsUnboundedAndIncompleteMessages() {
        CliTaskConversation conversation = new CliTaskConversation() {
            public void start(java.io.OutputStream input) { }
            public String accept(tools.jackson.databind.JsonNode event) { return null; }
        };
        assertThrows(java.io.IOException.class, () -> ZCodeCliClient.readProtocol(new java.io.ByteArrayInputStream("{}".getBytes()), conversation, ignored -> { }));
        assertThrows(java.io.IOException.class, () -> ZCodeCliClient.readProtocol(new java.io.ByteArrayInputStream("x".repeat(524289).getBytes()), conversation, ignored -> { }));
    }
}
