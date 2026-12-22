package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentDeliverableEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * REQ-5e0a9e11 T-15：交付物通道——submit_deliverable 只收当前员工工位目录内的普通文件（路径规范化后校验前缀，
 * 拒绝符号链接、目录与越界），扩展名白名单，单文件 ≤10 MB、单轮 ≤10 个（按 run_id 计数）；
 * 字节内容 SHA-256 入库（pm_agent_deliverable，created_by=运行发起人，message_id 由 finishChat 收尾回填）。
 * 入库后交付物不依赖服务器磁盘存活；平台不审核交付物内容（与对话文本同级的模型产出）。
 */
@Service
public class AgentDeliverableService {
    private static final Logger log = LoggerFactory.getLogger(AgentDeliverableService.class);
    /** 扩展名白名单与内容类型（Design §3 交付物通道）。 */
    private static final Map<String, String> ALLOWED_TYPES = Map.of(
            "html", "text/html", "htm", "text/html", "md", "text/markdown", "txt", "text/plain",
            "csv", "text/csv", "json", "application/json",
            "xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "png", "image/png", "jpg", "image/jpeg", "jpeg", "image/jpeg");
    private static final long MAX_FILE_BYTES = 10L * 1024 * 1024;
    private static final int MAX_PER_RUN = 10;

    private final AgentMapper mapper;
    private final AgentMemoryRuntime memory;
    private final ObjectMapper json;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public AgentDeliverableService(AgentMapper mapper, AgentMemoryRuntime memory, ObjectMapper json) {
        this(mapper, memory, json, Clock.systemUTC());
    }

    AgentDeliverableService(AgentMapper mapper, AgentMemoryRuntime memory, ObjectMapper json, Clock clock) {
        this.mapper = mapper;
        this.memory = memory;
        this.json = json;
        this.clock = clock;
    }

    /** MCP 工具 submit_deliverable：把工位目录内当前轮次生成的文件校验入库并交付给用户。 */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Map<String, Object> submitForChatRun(String path, String filename, String description) {
        var output = memory.requireTool("submit_deliverable");
        var run = output.run();
        Path file = output.resolve(path);
        String sourceName = file.getFileName().toString();
        requireAllowedExtension(sourceName);
        String safeFilename = filename == null || filename.isBlank() ? sourceName : filename.trim();
        validateFilename(safeFilename);
        requireAllowedExtension(safeFilename);
        String safeDescription = description == null ? "" : description.strip();
        if (safeDescription.length() > 500) throw new IllegalArgumentException("交付说明超过 500 字符上限");
        if (mapper.countDeliverablesByRun(run.id()) >= MAX_PER_RUN) {
            throw new IllegalArgumentException("本轮交付物已达上限（" + MAX_PER_RUN + " 个），请合并文件或精简交付");
        }
        byte[] content = output.read(file, (int) MAX_FILE_BYTES, "10 MB");
        String sha256 = sha256(content);
        var entity = new AgentDeliverableEntity(UUID.randomUUID().toString(), run.agentId(), run.id(), null,
                safeFilename, contentType(safeFilename), content.length, sha256, safeDescription, content,
                run.requestedBy(), now());
        mapper.insertDeliverable(entity);
        // 审计不落内容：路径、字节数与摘要足矣（Design §3 交付物通道）。
        mapper.insertAudit(UUID.randomUUID().toString(), "DELIVERABLE", entity.id(), "CREATE", "agent-runtime",
                json.writeValueAsString(Map.of("agentId", run.agentId(), "runId", run.id(),
                        "initiatedBy", run.requestedBy(), "filename", safeFilename,
                        "contentType", entity.contentType(), "sizeBytes", content.length, "sha256", sha256,
                        "sourcePath", "work/" + output.work().relativize(file).toString().replace('\\', '/'))), now());
        log.info("Agent chat deliverable submitted. runId={}, deliverableId={}, filename={}, sizeBytes={}",
                run.id(), entity.id(), safeFilename, content.length);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", entity.id());
        result.put("filename", safeFilename);
        result.put("contentType", entity.contentType());
        result.put("sizeBytes", content.length);
        result.put("sha256", sha256);
        result.put("runId", run.id());
        result.put("note", "交付物已入库，本轮对话结束后在消息下以附件卡片交付给使用者");
        return result;
    }

    private static void requireAllowedExtension(String name) {
        String extension = extensionOf(name);
        if (!ALLOWED_TYPES.containsKey(extension)) {
            throw new IllegalArgumentException("不支持的交付物类型: " + name + "（允许的扩展名："
                    + String.join("/", ALLOWED_TYPES.keySet().stream().sorted().toList()) + "）");
        }
    }

    private static void validateFilename(String filename) {
        if (filename.isEmpty()) throw new IllegalArgumentException("交付文件名不能为空");
        if (filename.length() > 200) throw new IllegalArgumentException("交付文件名超过 200 字符上限");
        if (filename.contains("/") || filename.contains("\\") || filename.contains("..")) {
            throw new IllegalArgumentException("交付文件名不能包含路径分隔符");
        }
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String contentType(String filename) {
        return ALLOWED_TYPES.get(extensionOf(filename));
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
}
