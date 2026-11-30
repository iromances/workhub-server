package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentMemoryEntryResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * REQ-5e0a9e11 T-06：平台级记忆——各通道共用的唯一记忆存储，挂在员工工位目录内。
 * 权威目录={@code {工位}/storage/cli/memories/projects/{slug}/memory/}（T-00 实测：ZCode 原生记忆随 ZCODE_STORAGE_DIR
 * 派生，slug 由固定 work 目录推出、每员工唯一）；条目为 Markdown 文件（YAML frontmatter 的 name/description/
 * metadata.type 加正文），{@code MEMORY.md} 为索引（不属于条目）。ZCode 原生直用同一目录；Codex 经 MCP 工具读写；
 * API 只读注入。写操作（UI 接口）在该员工有进行中的对话轮次时拒绝，避免与 CLI 写入互相覆盖。
 */
@Service
public class AgentMemoryService {
    private static final Logger log = LoggerFactory.getLogger(AgentMemoryService.class);
    static final String INDEX_FILE = "MEMORY.md";
    private static final Pattern NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+$");
    private static final Pattern TYPE_PATTERN = Pattern.compile("^[A-Za-z0-9_:-]{0,64}$");
    /** 单文件上限 256 KiB（Design §3 记忆）。 */
    private static final int MAX_ENTRY_BYTES = 256 * 1024;
    /** 注入预算：索引 + 条目总量超过 16000 字符时只注入索引并注明可按需读文件。 */
    private static final int INJECTION_BUDGET_CHARS = 16_000;
    private static final String INDEX_HEADER = "# Memory Index";
    private static final String DEFAULT_TYPE = "reference";

    private final AgentMapper mapper;
    private final AgentAccessService access;
    private final AgentWorkspaceService workspaces;
    private final ObjectMapper json;
    private final java.time.Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public AgentMemoryService(AgentMapper mapper, AgentAccessService access, AgentWorkspaceService workspaces, ObjectMapper json) {
        this(mapper, access, workspaces, json, java.time.Clock.systemUTC());
    }

    AgentMemoryService(AgentMapper mapper, AgentAccessService access, AgentWorkspaceService workspaces, ObjectMapper json, java.time.Clock clock) {
        this.mapper = mapper;
        this.access = access;
        this.workspaces = workspaces;
        this.json = json;
        this.clock = clock;
    }

    // ---- UI 接口路径 ----

    /** 条目列表：查看需 agent:task:view 且员工可见；MEMORY.md 不作为条目。 */
    public List<AgentMemoryEntryResponse> list(String agentId, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        access.requireAgent(actor, mapper.findAgent(agentId));
        var result = new ArrayList<AgentMemoryEntryResponse>();
        for (var entry : regularMemoryFiles(readDirectory(agentId))) {
            var parsed = parse(entry);
            if (parsed != null) result.add(parsed);
        }
        result.sort((a, b) -> a.name().compareTo(b.name()));
        return result;
    }

    /** 新建条目：写权限为员工归属人或 agent:manage；该员工有进行中的对话轮次时拒绝（UI 路径）。 */
    @Transactional
    public AgentMemoryEntryResponse create(String agentId, AgentMemoryEntryResponse.CreateRequest request, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var agent = mapper.findAgent(agentId);
        access.requireAgent(actor, agent);
        requireNoActiveTurn(agentId);
        String name = normalizeName(request.name());
        Path file = memoryDirectory(agentId).resolve(name + ".md");
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("同名记忆条目已存在: " + name);
        var entry = writeEntry(agentId, file, name, request.description(), request.type(), request.content(), actor.name(), "CREATE");
        rewriteIndex(memoryDirectory(agentId));
        return entry;
    }

    /** 修改条目：按 name 定位文件并保留文件名，重写内容与索引行。 */
    @Transactional
    public AgentMemoryEntryResponse update(String agentId, String name, AgentMemoryEntryResponse.UpdateRequest request, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var agent = mapper.findAgent(agentId);
        access.requireAgent(actor, agent);
        requireNoActiveTurn(agentId);
        Path file = requireEntryFile(agentId, name);
        var entry = writeEntry(agentId, file, normalizeName(name), request.description(), request.type(), request.content(), actor.name(), "UPDATE");
        rewriteIndex(memoryDirectory(agentId));
        return entry;
    }

    /** 删除条目：移除文件与索引行。 */
    @Transactional
    public void delete(String agentId, String name, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var agent = mapper.findAgent(agentId);
        access.requireAgent(actor, agent);
        requireNoActiveTurn(agentId);
        Path file = requireEntryFile(agentId, name);
        try {
            Files.deleteIfExists(file);
        } catch (IOException ex) {
            throw new IllegalStateException("无法删除记忆条目: " + name, ex);
        }
        rewriteIndex(memoryDirectory(agentId));
        audit(agentId, "DELETE", actor.name(), Map.of("name", name));
    }

    // ---- MCP 工具路径（memory_save / memory_delete）----

    /**
     * MCP 工具 memory_save：新建或按 name 覆盖更新当前运行员工的记忆。
     * 只作用于当前正在执行对话轮次的员工（从运行上下文取 agentId 定位工位）；
     * 不做进行中轮次拦截——工具就在该轮内执行，拦截会挡住 CLI 自己写记忆（Design §3 记忆）。
     */
    public Map<String, Object> saveForChatRun(String name, String description, String type, String content) {
        String agentId = requireSingleActiveChatAgent();
        Path file = memoryDirectory(agentId).resolve(normalizeName(name) + ".md");
        writeEntry(agentId, file, normalizeName(name), description, type, content, "agent-runtime", "SAVE");
        rewriteIndex(memoryDirectory(agentId));
        return Map.of("name", normalizeName(name), "agentId", agentId, "saved", true);
    }

    /** MCP 工具 memory_delete：删除当前运行员工的一条记忆。 */
    public Map<String, Object> deleteForChatRun(String name) {
        String agentId = requireSingleActiveChatAgent();
        Path file = requireEntryFile(agentId, name);
        try {
            Files.deleteIfExists(file);
        } catch (IOException ex) {
            throw new IllegalStateException("无法删除记忆条目: " + name, ex);
        }
        rewriteIndex(memoryDirectory(agentId));
        audit(agentId, "DELETE", "agent-runtime", Map.of("name", normalizeName(name)));
        return Map.of("name", normalizeName(name), "agentId", agentId, "deleted", true);
    }

    /** 平台同时只有一个员工在执行对话轮次时取其 agentId；并发对话轮次间无法从共享 MCP 令牌区分归属，明确拒绝。
     * 解析口径抽至 {@link AgentChatRunLocator}，与其他对话内 MCP 工具共用同一做法（REQ-5e0a9e11 T-13/T-15）。 */
    private String requireSingleActiveChatAgent() {
        return AgentChatRunLocator.requireSingleActiveChatAgent(mapper, "memory");
    }

    // ---- 注入（API 与 Codex 通道；ZCode 原生加载不注入）----

    /**
     * 记忆注入段：MEMORY.md 索引 + 各条目正文；合计超过 16000 字符只注入索引并注明可按需读文件（Design §3 注入预算）。
     * 无记忆目录或无条目时返回空串（不注入）。
     */
    public String injectionSection(String agentId) {
        Path directory = readDirectory(agentId);
        var files = regularMemoryFiles(directory);
        if (files.isEmpty()) return "";
        String index = readIndex(directory);
        var bodies = new StringBuilder();
        int total = index.length();
        for (Path file : files) {
            String body;
            try {
                body = Files.readString(file, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                continue;
            }
            bodies.append("\n----- ").append(file.getFileName()).append(" -----\n").append(body);
            total += body.length();
        }
        var section = new StringBuilder("## 长期记忆\n以下为该数字员工的长期记忆（平台记忆目录，跨会话可用）。\n\n").append(index);
        if (total > INJECTION_BUDGET_CHARS) {
            section = new StringBuilder("## 长期记忆\n以下为该数字员工的长期记忆索引；条目总量超过注入预算，此处仅注入索引，"
                    + "需要详情时可按文件名读取记忆目录中的对应文件。\n\n").append(index);
        } else {
            section.append(bodies);
        }
        return section.toString();
    }

    // ---- 目录与文件规则 ----

    /** 读目录：按 slug 推导（不创建）；不存在时扫描 projects 下各 memory 目录兜底（哈希推导与实际不一致时仍可读 CLI 已写记忆）。 */
    private Path readDirectory(String agentId) {
        Path computed = computedDirectory(agentId);
        if (Files.isDirectory(computed)) return computed;
        Path projects = workspaces.workspaceRoot(agentId).resolve("storage/cli/memories/projects");
        if (!Files.isDirectory(projects)) return computed;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(projects)) {
            var found = new ArrayList<Path>();
            for (Path entry : entries) {
                Path candidate = entry.resolve("memory");
                if (Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) found.add(candidate);
            }
            if (found.size() == 1) return found.getFirst();
        } catch (IOException ex) {
            log.warn("Agent memory fallback scan failed. agentId={}", agentId, ex);
        }
        return computed;
    }

    /** 写目录：始终按 slug 推导（不存在则创建），保证平台与 CLI 写同一位置。 */
    private Path memoryDirectory(String agentId) {
        Path directory = computedDirectory(workspaces.ensureWorkspace(agentId).resolve("work"));
        try {
            Files.createDirectories(directory);
        } catch (IOException ex) {
            throw new IllegalStateException("无法创建记忆目录: " + directory, ex);
        }
        return directory;
    }

    /** slug 推导目录（不创建、不触发工位重建）。 */
    private Path computedDirectory(String agentId) {
        return computedDirectory(workspaces.workspaceRoot(agentId).resolve("work"));
    }

    private static Path computedDirectory(Path work) {
        return work.getParent().resolve("storage/cli/memories/projects/" + slug(work) + "/memory");
    }

    /**
     * slug 推导（T-00 实测规则）：清洗后的 work 目录名 + 工作目录绝对路径（Windows 转小写归一）SHA-256 前 16 位。
     * work 目录名固定为 work，清洗后仍为 work；每员工绝对路径唯一 → slug 每员工唯一。
     */
    static String slug(Path workDirectory) {
        Path absolute = workDirectory.toAbsolutePath().normalize();
        String name = absolute.getFileName().toString().replaceAll("[^A-Za-z0-9_-]", "-");
        String identity = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? absolute.toString().toLowerCase(Locale.ROOT) : absolute.toString();
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8)));
            return name + "-" + hash.substring(0, 16);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 普通条目文件：除 MEMORY.md 外的 *.md；拒绝符号链接与子目录。 */
    private static List<Path> regularMemoryFiles(Path directory) {
        var files = new ArrayList<Path>();
        if (!Files.isDirectory(directory)) return files;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory, "*.md")) {
            for (Path entry : entries) {
                if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) continue;
                if (INDEX_FILE.equals(entry.getFileName().toString())) continue;
                files.add(entry);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取记忆目录: " + directory, ex);
        }
        files.sort((a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()));
        return files;
    }

    private AgentMemoryEntryResponse writeEntry(String agentId, Path file, String name, String description, String type,
                                                String content, String actor, String action) {
        String safeType = type == null || type.isBlank() ? DEFAULT_TYPE : type.trim();
        if (!TYPE_PATTERN.matcher(safeType).matches()) throw new IllegalArgumentException("记忆类型只能包含字母、数字、_、:、-");
        String safeDescription = description == null ? "" : description.strip();
        String body = content == null ? "" : content;
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_ENTRY_BYTES) throw new IllegalArgumentException("记忆条目超过 256 KiB 上限");
        var formatted = new StringBuilder("---\n")
                .append("name: ").append(name).append('\n')
                .append("description: ").append(safeDescription.replace("\n", " ")).append('\n')
                .append("metadata:\n").append("  node_type: memory\n").append("  type: ").append(safeType).append('\n')
                .append("---\n\n")
                .append(body.endsWith("\n") || body.isEmpty() ? body : body + "\n");
        try {
            Files.createDirectories(file.getParent());
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("记忆条目路径不是普通文件: " + name);
            }
            Files.writeString(file, formatted.toString(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("无法写入记忆条目: " + name, ex);
        }
        audit(agentId, action, actor, Map.of("name", name, "type", safeType,
                "contentLength", body.length(), "sizeBytes", formatted.toString().getBytes(StandardCharsets.UTF_8).length));
        return parse(file);
    }

    /** 解析条目：frontmatter（name/description/metadata.type）+ 正文；格式不符按全文兜底（不阻断列表）。 */
    private AgentMemoryEntryResponse parse(Path file) {
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            String name = file.getFileName().toString().replaceFirst("\\.md$", "");
            String description = "";
            String type = DEFAULT_TYPE;
            String content = raw;
            if (raw.startsWith("---\n")) {
                int end = raw.indexOf("\n---\n", 4);
                if (end > 0) {
                    String frontmatter = raw.substring(4, end);
                    content = raw.substring(end + 5).strip();
                    for (String line : frontmatter.split("\n")) {
                        if (line.startsWith("description:")) description = line.substring("description:".length()).trim();
                        if (line.trim().startsWith("type:")) type = line.trim().substring("type:".length()).trim();
                    }
                }
            }
            return new AgentMemoryEntryResponse(name, description, type, content,
                    Files.size(file), LocalDateTime.ofInstant(Files.getLastModifiedTime(file).toInstant(), ZoneOffset.UTC));
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取记忆条目: " + file, ex);
        }
    }

    /** 索引维护：MEMORY.md 每条一行的索引（- [name](file.md) — description），随增删改整体重写，格式与 ZCode 原生一致。 */
    private void rewriteIndex(Path directory) {
        var sb = new StringBuilder(INDEX_HEADER).append("\n");
        for (Path file : regularMemoryFiles(directory)) {
            var parsed = parse(file);
            if (parsed == null) continue;
            sb.append("\n- [").append(indexTitle(parsed)).append("](").append(file.getFileName()).append(")")
                    .append(parsed.description().isBlank() ? "" : " — " + parsed.description().replace("\n", " "));
        }
        try {
            Files.createDirectories(directory);
            Files.writeString(directory.resolve(INDEX_FILE), sb + "\n", StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("无法写入记忆索引", ex);
        }
    }

    private static String indexTitle(AgentMemoryEntryResponse entry) {
        return entry.description().isBlank() ? entry.name() : entry.description();
    }

    private String readIndex(Path directory) {
        try {
            Path index = directory.resolve(INDEX_FILE);
            return Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS) ? Files.readString(index, StandardCharsets.UTF_8) : INDEX_HEADER + "\n";
        } catch (IOException ex) {
            return INDEX_HEADER + "\n";
        }
    }

    private Path requireEntryFile(String agentId, String name) {
        String safeName = normalizeName(name);
        Path file = readDirectory(agentId).resolve(safeName + ".md");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("记忆条目不存在: " + safeName);
        return file;
    }

    /** 名称归一：允许携带 .md 后缀（路径参数习惯），校验 ^[A-Za-z0-9_-]+$。 */
    private static String normalizeName(String name) {
        String value = name == null ? "" : name.trim();
        if (value.endsWith(".md")) value = value.substring(0, value.length() - 3);
        if (!NAME_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("记忆名称只能包含字母、数字、下划线和中划线: " + name);
        }
        return value;
    }

    /** UI 写操作并发保护：该员工有进行中的对话轮次时拒绝（Design §3 记忆；409 语义由接口层映射）。 */
    private void requireNoActiveTurn(String agentId) {
        if (mapper.countActiveChatRuns(agentId) > 0) {
            throw new IllegalStateException("该数字员工正在对话中，为避免与 CLI 写入互相覆盖，请等待本轮结束后再修改记忆");
        }
    }

    private void audit(String agentId, String action, String actor, Object payload) {
        mapper.insertAudit(UUID.randomUUID().toString(), "MEMORY", agentId, action, actor,
                json.writeValueAsString(payload), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    }
}
