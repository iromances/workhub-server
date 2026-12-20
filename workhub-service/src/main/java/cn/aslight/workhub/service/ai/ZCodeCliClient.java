package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.service.runtime.PrivateFiles;
import cn.aslight.workhub.service.runtime.HostTools;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 复用已安装 ZCode 和认证材料；不安装、升级、改写用户配置或套用 Codex 参数。 */
@Component
public class ZCodeCliClient {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ZCodeCliClient.class);
    private static final String PERSONAL_CONFIG_LABEL = "ZCode 个人 Provider 配置";
    private final ObjectMapper json;
    private final ZCodeLocator locator;
    @Autowired public ZCodeCliClient(ObjectMapper json) { this(json, ZCodeLocator.host()); }
    ZCodeCliClient(ObjectMapper json, ZCodeLocator locator) { this.json = json; this.locator = locator; }

    public void preflight(AiProviderConfigEntity provider) throws IOException, InterruptedException {
        var command = new ArrayList<>(command(provider)); command.add("--help");
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        restrictEnvironment(builder.environment());
        Process process = builder.start(); var bytes = new ByteArrayOutputStream();
        Thread reader = Thread.ofVirtual().start(() -> {
            try (var stream = process.getInputStream()) { bytes.write(stream.readNBytes(65537)); }
            catch (IOException ignored) { }
        });
        try {
            // CJS 冷启动在 Windows 杀软扫描或并发场景下可超 15 秒，预检预算放宽至 30 秒；CLI 本体异常仍由后续会话回执校验。
            if (!process.waitFor(30, TimeUnit.SECONDS)) throw new IllegalArgumentException("ZCode CLI 预检超时");
            reader.join(1000);
            if (reader.isAlive() || bytes.size() > 65536 || process.exitValue() != 0) throw new IllegalArgumentException("ZCode CLI 无法启动；CJS 分发需要 22.5 以上、支持 node:sqlite 的 Node，请检查 PATH 上的 node，或在接入配置里填写 Node 程序");
            String help = bytes.toString(StandardCharsets.UTF_8);
            // 跟随服务配置指向的 CLI 版本；具体协议兼容性由后续会话回执验证。
            if (help.lines().noneMatch(line -> line.stripLeading().matches("app-server(?:\\s.*)?"))) {
                throw new IllegalArgumentException("当前 ZCode CLI 未提供 app-server 命令，无法启动原生协议会话");
            }
        } finally { stopTree(process, new LinkedHashMap<>()); }
    }

    /**
     * REQ-5e0a9e11 T-04：数字员工对话会话启动（REQ-c051a911 起是数字员工唯一的运行方式）。要点（T-00 实测）：
     * - {@code ZCODE_STORAGE_DIR}/{@code ZCODE_SESSION_DB_PATH} 指向员工工位 {@code {workspace}/storage}——
     *   会话库与原生记忆随工位持久（记忆根={storage}/cli/memories/...），跨轮次 resume 与记忆沉淀同源；
     * - Provider 配置副本与 LOG_DIR 放每轮临时目录（turnDirectory，轮次结束删除）；cwd=工位 work/；
     * - 不传 toolAllowlist、不传输出 schema、不要求写结果文件（由 {@link ZCodeChatConversation} 保证）。
     */
    public CliTaskLaunch prepareChat(AiProviderConfigEntity provider, String model, String reasoning, Path workspace,
                                     Path turnDirectory, String resumeSessionId, String message,
                                     String mcpUrl, String token, ChatConversation.Listener events) throws IOException {
        Path work = PrivateFiles.directory(workspace.resolve("work"));
        Path storage = PrivateFiles.directory(workspace.resolve("storage"));
        var personalConfig = copyConfiguration(provider, turnDirectory);
        var command = new ArrayList<>(command(provider));
        command.addAll(List.of("app-server", "--stdio", "--cwd", work.toString()));
        var builder = new ProcessBuilder(command).directory(work.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        restrictEnvironment(builder.environment());
        builder.environment().put("ZCODE_BUILTIN_PROVIDER_CONFIG_FILE", turnDirectory.resolve("builtin.json").toString());
        builder.environment().put("ZCODE_PERSONAL_PROVIDER_CONFIG_FILE", turnDirectory.resolve("provider.json").toString());
        builder.environment().put("ZCODE_STORAGE_DIR", storage.toString());
        builder.environment().put("ZCODE_SESSION_DB_PATH", storage.resolve("session.db").toString());
        builder.environment().put("ZCODE_LOG_DIR", PrivateFiles.directory(turnDirectory.resolve("logs")).toString());
        return new CliTaskLaunch(builder, new ZCodeChatConversation(json, work, resumeSessionId,
                AiCliType.selection(model, reasoning, personalConfig), message, mcpUrl, token, events));
    }

    public CliTaskLaunch prepare(AiProviderConfigEntity provider, String model, String reasoning, Path directory, Path output,
                          String prompt, List<String> toolNames, String mcpUrl, String token) throws IOException {
        return prepare(provider, model, reasoning, directory, output, prompt, toolNames, mcpUrl, token, null);
    }

    public CliTaskLaunch prepare(AiProviderConfigEntity provider, String model, String reasoning, Path directory, Path output,
                          String prompt, List<String> toolNames, String mcpUrl, String token, String finalResultSchema) throws IOException {
        return prepare(provider, model, reasoning, directory, output, prompt, toolNames, mcpUrl, token, finalResultSchema, List.of());
    }

    /** 图片路径仅由会话转为 session/send 附件提交，不改变工具面与目录隔离。 */
    public CliTaskLaunch prepare(AiProviderConfigEntity provider, String model, String reasoning, Path directory, Path output,
                          String prompt, List<String> toolNames, String mcpUrl, String token, String finalResultSchema,
                          List<String> imagePaths) throws IOException {
        var selection = AiCliType.selection(model, reasoning, personalConfig(provider));
        var builder = prepareBuilder(provider, directory, mcpUrl != null);
        List<String> images = imagePaths == null ? List.of() : List.copyOf(imagePaths);
        return new CliTaskLaunch(builder, new ZCodeTaskConversation(json, directory.resolve("work"), output, prompt, selection, toolNames, mcpUrl, token, finalResultSchema, images));
    }

    /** 仓库读取场景：schema 仅用于终稿格式校正，不进入 CLI 结构化输出参数。 */
    public CliTaskLaunch prepareStructuredWithoutCliSchema(AiProviderConfigEntity provider, String model, String reasoning, Path directory, Path output,
                                                           String prompt, List<String> toolNames, String mcpUrl, String token,
                                                           String schemaForFormatting, List<String> imagePaths) throws IOException {
        var selection = AiCliType.selection(model, reasoning, personalConfig(provider));
        var builder = prepareBuilder(provider, directory, mcpUrl != null);
        List<String> images = imagePaths == null ? List.of() : List.copyOf(imagePaths);
        return new CliTaskLaunch(builder, ZCodeTaskConversation.structuredNoCliSchema(json, directory.resolve("work"), output, prompt,
                selection, toolNames == null ? List.of() : List.copyOf(toolNames), mcpUrl, token, schemaForFormatting, images));
    }

    ProcessBuilder prepareBuilder(AiProviderConfigEntity provider, Path directory, boolean mcpEnabled) throws IOException {
        var command = new ArrayList<>(command(provider));
        Path taskProfile = PrivateFiles.directory(directory.resolve("profile"));
        Path configDirectory = PrivateFiles.directory(taskProfile.resolve(".zcode/cli"));
        Path storage = PrivateFiles.directory(directory.resolve("storage"));
        Path work = PrivateFiles.directory(directory.resolve("work"));
        // 独立目录作为项目边界，避免父目录的项目配置参与当前任务。
        PrivateFiles.directory(work.resolve(".git"));
        var config = Map.of("features", Map.of("mcp", mcpEnabled, "memory", false, "subagent", false, "skill", false, "compact", false, "rewind", false),
                "memory", Map.of("use", false), "plugins", Map.of("enabled", false), "skills", Map.of("enabled", false, "includeInstructions", false),
                "hooks", Map.of("enabled", false), "mcp", Map.of("servers", Map.of()));
        PrivateFiles.writeNew(configDirectory.resolve("config.json"), json.writeValueAsBytes(config));
        Path builtin = resolveBuiltin(provider);
        Path personal = personal(provider);
        copyConfig(builtin, directory.resolve("builtin.json"), "ZCode 内置 Provider 定义");
        copyConfig(personal, directory.resolve("provider.json"), PERSONAL_CONFIG_LABEL);
        Path privateState = PrivateFiles.directory(taskProfile.resolve(".zcode/v2"));
        // 只复制选定配置旁的认证及设备状态；刷新与遥测写入只发生在本次私有目录。
        copyOptionalState(personal.getParent().resolve("credentials.json"), privateState.resolve("credentials.json"));
        copyOptionalState(personal.getParent().resolve("telemetry-state.json"), privateState.resolve("telemetry-state.json"));
        command.addAll(List.of("app-server", "--stdio", "--cwd", work.toString()));
        var builder = new ProcessBuilder(command).directory(work.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        restrictEnvironment(builder.environment());
        // 仅设置子进程的真实用户目录语义，不改 WorkHub 进程、用户 shell 或现有 ZCode 配置。
        builder.environment().put("HOME", taskProfile.toString());
        if (HostTools.windows()) {
            for (String name : List.of("USERPROFILE", "APPDATA", "LOCALAPPDATA", "TEMP", "TMP")) {
                builder.environment().put(name, taskProfile.toString());
            }
        }
        builder.environment().put("ZCODE_DATA_BASE_DIR", taskProfile.toString());
        builder.environment().put("ZCODE_BUILTIN_PROVIDER_CONFIG_FILE", directory.resolve("builtin.json").toString());
        builder.environment().put("ZCODE_PERSONAL_PROVIDER_CONFIG_FILE", directory.resolve("provider.json").toString());
        builder.environment().put("ZCODE_STORAGE_DIR", storage.toString());
        builder.environment().put("ZCODE_SESSION_DB_PATH", storage.resolve("session.db").toString());
        builder.environment().put("ZCODE_LOG_DIR", PrivateFiles.directory(directory.resolve("logs")).toString());
        builder.environment().put("ZCODE_MAX_TOOL_CONCURRENCY", "1");
        return builder;
    }

    /** 既有文本整理/连接测试也走原生协议，但没有企业工具授权。 */
    public String execute(AiProviderConfigEntity provider, String model, String reasoning, String prompt, int seconds,
                          List<String> imagePaths, String finalResultSchema, String mcpUrl, String mcpToken, List<String> toolNames) throws IOException, InterruptedException {
        return execute(provider, model, reasoning, prompt, seconds, imagePaths, finalResultSchema, false, mcpUrl, mcpToken, toolNames);
    }

    /**
     * structuredNoCliSchema：不把 schema 传进 CLI 结构化输出（避免阻断 MCP 工具调用），
     * 但终稿必须是 JSON 对象；模型交文本时用 schema 强制格式校正一次。
     */
    public String executeStructuredWithoutCliSchema(AiProviderConfigEntity provider, String model, String reasoning, String prompt, int seconds,
                                                    List<String> imagePaths, String schemaForFormatting, String mcpUrl, String mcpToken, List<String> toolNames) throws IOException, InterruptedException {
        return execute(provider, model, reasoning, prompt, seconds, imagePaths, schemaForFormatting, true, mcpUrl, mcpToken, toolNames);
    }

    private String execute(AiProviderConfigEntity provider, String model, String reasoning, String prompt, int seconds,
                           List<String> imagePaths, String finalResultSchema, boolean schemaOnlyForFormatting,
                           String mcpUrl, String mcpToken, List<String> toolNames) throws IOException, InterruptedException {
        return execute(provider, model, reasoning, prompt, seconds, imagePaths, finalResultSchema, schemaOnlyForFormatting, mcpUrl, mcpToken, toolNames, null);
    }

    public String executeRecoverableAnalysis(AiProviderConfigEntity provider, String model, String reasoning, String prompt, int seconds,
                                             List<String> imagePaths, String schema, String mcpUrl, String token, List<String> tools,
                                             AiResultRecovery.Session recovery) throws IOException, InterruptedException {
        return execute(provider, model, reasoning, prompt, seconds, imagePaths, schema, true, mcpUrl, token, tools, recovery);
    }

    private String execute(AiProviderConfigEntity provider, String model, String reasoning, String prompt, int seconds,
                           List<String> imagePaths, String finalResultSchema, boolean schemaOnlyForFormatting,
                           String mcpUrl, String mcpToken, List<String> toolNames, AiResultRecovery.Session recovery) throws IOException, InterruptedException {
        if (seconds < 1 || seconds > 14400 || prompt == null || (recovery == null && prompt.length() > 180000)) throw new IllegalArgumentException("ZCode 任务输入或时间预算无效");
        List<String> images = imagePaths == null ? List.of() : List.copyOf(imagePaths);
        preflight(provider);
        Path directory = PrivateFiles.tempDirectory("workhub-zcode-");
        Process process = null; boolean stopped = false;
        var descendants = new LinkedHashMap<Long, ProcessHandle>();
        try {
            Path output = directory.resolve("result.json");
            var launch = schemaOnlyForFormatting
                    ? prepareStructuredWithoutCliSchema(provider, model, reasoning, directory, output, prompt, toolNames == null ? List.of() : List.copyOf(toolNames), mcpUrl, mcpToken, finalResultSchema, images)
                    : prepare(provider, model, reasoning, directory, output, prompt, toolNames == null ? List.of() : List.copyOf(toolNames), mcpUrl, mcpToken, finalResultSchema, images);
            if (recovery != null) ((ZCodeTaskConversation) launch.conversation()).analysisRecovery(recovery);
            process = launch.builder().start(); Process observed = process;
            var failure = new AtomicReference<Exception>();
            Thread writer = Thread.ofVirtual().start(() -> {
                try { launch.conversation().start(observed.getOutputStream()); }
                catch (Exception ex) { failure.compareAndSet(null, ex); }
            });
            Thread reader = Thread.ofVirtual().start(() -> {
                try { readProtocol(observed.getInputStream(), launch.conversation(),
                        progress -> log.info("ZCode task progress. pid={}, message={}", observed.pid(), progress)); }
                catch (Exception ex) { failure.set(ex); }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (process.isAlive()) {
                process.descendants().forEach(child -> descendants.put(child.pid(), child));
                if (failure.get() != null) throw new IllegalStateException("ZCode 协议执行失败", failure.get());
                if (System.nanoTime() >= deadline) throw new IllegalStateException("ZCode CLI 调用超时");
                process.waitFor(100, TimeUnit.MILLISECONDS);
            }
            stopped = stopTree(process, descendants); reader.join(1000); writer.join(1000);
            if (!stopped || reader.isAlive() || writer.isAlive() || failure.get() != null || process.exitValue() != 0) throw new IllegalStateException("ZCode CLI 未返回有效终态", failure.get());
            if (!Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException("ZCode CLI 最终产物文件缺失或不是普通文件");
            return Files.readString(output);
        } finally {
            boolean interrupted = Thread.interrupted();
            if (process != null && !stopped) stopped = stopTree(process, descendants);
            if (process == null || stopped) delete(directory);
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    public static void readProtocol(InputStream input, CliTaskConversation conversation, java.util.function.Consumer<String> progress) throws IOException {
        var json = new ObjectMapper();
        try (var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            char[] chars = new char[2048]; var line = new StringBuilder(); long total = 0; int count;
            while ((count = reader.read(chars)) >= 0) {
                total += count;
                if (!conversation.unlimitedResultMessages() && total > 64_000_000) throw new IOException("CLI 协议输出超过上限");
                for (int i = 0; i < count; i++) {
                    if (chars[i] == '\n') {
                        if (!line.isEmpty()) {
                            String text = conversation.accept(json.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(line.toString()));
                            if (text != null) progress.accept(text);
                        }
                        line.setLength(0);
                    } else if (conversation.unlimitedResultMessages() || line.length() < 524288) line.append(chars[i]);
                    else throw new IOException("CLI 协议单条消息超过上限");
                }
            }
            if (!line.isEmpty()) throw new IOException("CLI 协议消息不完整");
        }
    }

    /** 本机 ZCode 脚本由 node 运行；运行程序留空时取 PATH 上的 node。 */
    private List<String> command(AiProviderConfigEntity provider) {
        Path script = script(provider);
        if (script == null) return List.of(executable(provider.getCliCommand()));
        return List.of(executable(locator.node(provider.getCliRuntimeCommand())), script.toString());
    }

    /**
     * 本次使用的 zcode.cjs：配置留空或填 zcode 时由本机定位，其余按配置的绝对路径；
     * 非 CJS 分发返回 null，按普通程序处理。
     */
    private Path script(AiProviderConfigEntity provider) {
        String configured = provider.getCliCommand() == null ? "" : provider.getCliCommand().trim();
        boolean automatic = configured.isEmpty() || configured.equalsIgnoreCase("zcode") || configured.equalsIgnoreCase("zcode.cjs");
        if (!automatic && !configured.endsWith(".cjs")) return null;
        Path script = automatic ? locator.script() : absolute(configured);
        if (!Files.isRegularFile(script) || !Files.isReadable(script)) throw new IllegalArgumentException("ZCode CLI 文件不存在或不可读");
        return script;
    }
    private Path resolveBuiltin(AiProviderConfigEntity provider) {
        if (provider.getCliBuiltinConfigPath() != null && !provider.getCliBuiltinConfigPath().isBlank()) return absolute(provider.getCliBuiltinConfigPath());
        Path script = script(provider);
        if (script != null && script.getParent() != null && script.getParent().getFileName().toString().equals("glm")) {
            Path candidate = script.getParent().getParent().resolve("config/provider/zcode-builtin.json");
            if (Files.isRegularFile(candidate)) return candidate;
        }
        throw new IllegalArgumentException("请配置已安装 ZCode 分发包的内置 Provider 定义文件路径");
    }
    private Path personal(AiProviderConfigEntity provider) {
        return provider.getCliPersonalConfigPath() == null || provider.getCliPersonalConfigPath().isBlank()
                ? Path.of(System.getProperty("user.home"), ".zcode", "v2", "provider_config.json") : absolute(provider.getCliPersonalConfigPath());
    }
    /** 把本机 ZCode 的内置与个人配置复制为本次会话的私有副本，返回个人配置的解析结果供模型解析。 */
    private JsonNode copyConfiguration(AiProviderConfigEntity provider, Path directory) throws IOException {
        copyConfig(resolveBuiltin(provider), directory.resolve("builtin.json"), "ZCode 内置 Provider 定义");
        return copyConfig(personal(provider), directory.resolve("provider.json"), PERSONAL_CONFIG_LABEL);
    }
    record CatalogConfigSource(JsonNode builtin, JsonNode personal, Set<String> entitledAccountProviders) { }

    /** 直接读取本机 ZCode 内置与个人配置供模型目录解析；仅检查账号供应商凭据键是否就绪，不向外暴露任何密钥原文。 */
    CatalogConfigSource loadCatalogConfig(AiProviderConfigEntity provider) throws IOException {
        Path builtinPath = resolveBuiltin(provider);
        Path personalPath = personal(provider);
        var builtin = readConfigFile(readRegularFile(builtinPath, "ZCode 内置 Provider 定义"), "ZCode 内置 Provider 定义");
        var personal = readConfigFile(readRegularFile(personalPath, PERSONAL_CONFIG_LABEL), PERSONAL_CONFIG_LABEL);
        Path personalDir = personalPath.getParent();
        Path credentialsPath = personalDir == null ? null : personalDir.resolve("credentials.json");
        Set<String> entitled = resolveEntitledAccountProviders(builtin, credentialsPath);
        return new CatalogConfigSource(builtin, personal, entitled);
    }

    private Set<String> resolveEntitledAccountProviders(JsonNode builtin, Path credentialsPath) throws IOException {
        if (credentialsPath == null || !Files.exists(credentialsPath, LinkOption.NOFOLLOW_LINKS)) return Set.of();
        var providerRules = builtin.path("config").path("providerConfigRules").path("providerRules");
        if (!providerRules.isArray() || providerRules.isEmpty()) return Set.of();
        boolean hasAccountProviders = false;
        for (var rule : providerRules) {
            if ("zhipu-account".equals(rule.path("config").path("access").path("type").asText())) {
                hasAccountProviders = true;
                break;
            }
        }
        if (!hasAccountProviders) return Set.of();
        if (!Files.isRegularFile(credentialsPath, LinkOption.NOFOLLOW_LINKS) || Files.size(credentialsPath) > 1_000_000) {
            throw new IllegalArgumentException("ZCode 认证或设备状态文件不是有效普通文件");
        }
        var credentials = readConfig(Files.readAllBytes(credentialsPath), "ZCode 认证或设备状态");
        if (!credentials.isObject()) throw new IllegalArgumentException("ZCode 认证或设备状态格式不兼容");
        var entitled = new LinkedHashSet<String>();
        for (var rule : providerRules) {
            var access = rule.path("config").path("access");
            if (!"zhipu-account".equals(access.path("type").asText())) continue;
            String providerId = rule.path("providerId").asText("").trim();
            String accountType = access.path("accountType").asText("").trim();
            if (providerId.isEmpty()) continue;
            String identity = credentialText(credentials, "account-provider:" + providerId + ":identity");
            if (identity.isEmpty()) continue;
            String authSource = credentialText(credentials, "account-provider:" + providerId + ":auth-source");
            String credentialKey = "manual".equals(authSource)
                    ? "account-provider:coding-plan:" + providerId + ":account:" + encodeUriComponent(identity) + ":api-key"
                    : accountOAuthTokenKey(accountType);
            if (!credentialKey.isEmpty() && !credentialText(credentials, credentialKey).isEmpty()) {
                entitled.add(providerId);
            }
        }
        return Set.copyOf(entitled);
    }

    private static String credentialText(JsonNode credentials, String key) {
        var node = credentials.get(key);
        return node != null && node.isTextual() ? node.asText().trim() : "";
    }

    private static String accountOAuthTokenKey(String accountType) {
        if ("zai".equals(accountType)) return "oauth:zai:access_token";
        if ("bigmodel".equals(accountType)) return "oauth:bigmodel:access_token";
        return "";
    }

    private static String encodeUriComponent(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("%21", "!")
                .replace("%27", "'")
                .replace("%28", "(")
                .replace("%29", ")")
                .replace("%7E", "~");
    }

    private JsonNode personalConfig(AiProviderConfigEntity provider) throws IOException {
        return readConfigFile(readRegularFile(personal(provider), PERSONAL_CONFIG_LABEL), PERSONAL_CONFIG_LABEL);
    }
    private JsonNode copyConfig(Path source, Path target, String label) throws IOException {
        byte[] raw = readRegularFile(source, label);
        var config = readConfigFile(raw, label);
        PrivateFiles.writeNew(target, raw);
        return config;
    }
    private byte[] readRegularFile(Path source, String label) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) > 2_000_000) throw new IllegalArgumentException(label + "不存在、为链接或超过上限");
        return Files.readAllBytes(source);
    }
    private JsonNode readConfigFile(byte[] raw, String label) {
        var config = readConfig(raw, label);
        if (!config.isObject() || config.path("schemaVersion").asInt() != 1 || !config.path("config").isObject()) throw new IllegalArgumentException(label + "格式不兼容");
        return config;
    }
    private void copyOptionalState(Path source, Path target) throws IOException {
        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) > 1_000_000) throw new IllegalArgumentException("ZCode 认证或设备状态文件不是有效普通文件");
        byte[] raw = Files.readAllBytes(source);
        if (!readConfig(raw, "ZCode 认证或设备状态").isObject()) throw new IllegalArgumentException("ZCode 认证或设备状态格式不兼容");
        PrivateFiles.writeNew(target, raw);
    }
    private tools.jackson.databind.JsonNode readConfig(byte[] raw, String label) {
        try { return json.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw); }
        catch (RuntimeException ex) { throw new IllegalArgumentException(label + "不是有效 JSON，请在 ZCode 中修复配置"); }
    }
    private static Path absolute(String text) {
        if (text == null || text.isBlank() || text.indexOf('\n') >= 0 || text.indexOf('\0') >= 0) throw new IllegalArgumentException("ZCode 路径无效");
        Path path = Path.of(text); if (!path.isAbsolute()) throw new IllegalArgumentException("ZCode 配置及 CJS 文件需使用绝对路径");
        return path.normalize();
    }
    static String executable(String command) {
        return HostTools.executable(command);
    }
    static void restrictEnvironment(Map<String, String> environment) {
        environment.keySet().removeIf(key -> !HostTools.windowsEnvironment(key) && !Set.of("PATH", "HOME", "USER", "LANG", "LC_ALL", "TMPDIR", "SSL_CERT_FILE", "SSL_CERT_DIR", "NODE_EXTRA_CA_CERTS", "SSH_AUTH_SOCK").contains(key)
                && !key.startsWith("CODEX_SANDBOX"));
    }
    public static boolean stopTree(Process process, Map<Long, ProcessHandle> descendants) {
        process.descendants().forEach(child -> descendants.put(child.pid(), child));
        descendants.values().forEach(child -> { if (child.isAlive()) child.destroy(); });
        if (process.isAlive()) process.destroy();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        do {
            descendants.values().forEach(child -> { if (child.isAlive()) child.destroyForcibly(); });
            if (process.isAlive()) process.destroyForcibly();
            if (!process.isAlive() && descendants.values().stream().noneMatch(ProcessHandle::isAlive)) return true;
            try { Thread.sleep(20); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); return false; }
        } while (System.nanoTime() < deadline);
        return false;
    }
    public static void delete(Path directory) {
        try (var paths = Files.walk(directory)) { paths.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException ignored) { } }); }
        catch (IOException ignored) { }
    }
}
