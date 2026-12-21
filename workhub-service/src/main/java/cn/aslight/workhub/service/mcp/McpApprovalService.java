package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.mcp.McpApprovalMapper;
import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.model.mcp.McpApprovalRequestEntity;
import cn.aslight.workhub.model.mcp.McpApprovalResponse;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.system.SysRoleEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.system.SystemAuditService;
import cn.aslight.workhub.service.project.BusinessLineNames;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * MCP 高风险调用人工二次授权引擎。
 *
 * <p>核心防绕过保障：
 * 1. 审批建单时冻结完整参数 JSON 并计算 SHA-256 指纹；
 * 2. 人工在独立确认页（或未来企微卡片）同意后，通过数据库原子 CAS 认领并用冻结参数直接执行，杜绝并发重复执行与参数篡改；
 * 3. 同时支持“短等待直接返回”与“超时后 AI 凭单号回查”。</p>
 */
@Service
public class McpApprovalService {

    private static final DateTimeFormatter NO_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final McpApprovalMapper approvalMapper;
    private final McpGovernanceConfigService governanceConfigService;
    private final McpExternalOutputMasker externalOutputMasker;
    private final SysUserMapper sysUserMapper;
    private final SysRoleMapper sysRoleMapper;
    private final SystemAuditService auditService;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, CompletableFuture<McpApprovalRequestEntity>> waiters = new ConcurrentHashMap<>();
    /** 业务线写给人看的文字（名称（编码））；单元测试里不接，不接时只写编码。 */
    private BusinessLineNames businessLineNames = BusinessLineNames.none();

    @Autowired(required = false)
    void setBusinessLineNames(BusinessLineNames businessLineNames) {
        this.businessLineNames = businessLineNames;
    }

    private volatile FrozenToolExecutor frozenToolExecutor;

    @Autowired
    public McpApprovalService(McpApprovalMapper approvalMapper,
                              McpGovernanceConfigService governanceConfigService,
                              McpExternalOutputMasker externalOutputMasker,
                              SysUserMapper sysUserMapper,
                              SysRoleMapper sysRoleMapper,
                              @Autowired(required = false) SystemAuditService auditService) {
        this.approvalMapper = approvalMapper;
        this.governanceConfigService = governanceConfigService;
        this.externalOutputMasker = externalOutputMasker;
        this.sysUserMapper = sysUserMapper;
        this.sysRoleMapper = sysRoleMapper;
        this.auditService = auditService;
        this.objectMapper = new ObjectMapper();
    }

    /**
     * 由 McpRuntimeService 在启动时注册冻结工具执行器，避免服务间循环依赖。
     */
    public void registerFrozenToolExecutor(FrozenToolExecutor executor) {
        this.frozenToolExecutor = executor;
    }

    /**
     * 创建待授权单，推送独立确认通知，并在短等待窗口内同步等待审批结果。
     */
    public AwaitResult createAndAwait(McpCallerContext caller,
                                      String toolName,
                                      String capabilityGroup,
                                      String businessLineCode,
                                      String environmentCode,
                                      JsonNode arguments,
                                      McpRiskGovernanceService.RiskEvaluation risk,
                                      String baseUrl) {
        var config = governanceConfigService.getEntity();
        int ttlSeconds = config.getApprovalTtlSeconds() == null ? 300 : config.getApprovalTtlSeconds();
        int waitSeconds = config.getApprovalWaitSeconds() == null ? 30 : Math.min(60, Math.max(0, config.getApprovalWaitSeconds()));
        String approvalMode = StringUtils.hasText(risk.approvalModeOverride())
                ? risk.approvalModeOverride()
                : (StringUtils.hasText(config.getApprovalMode()) ? config.getApprovalMode() : "SELF_CONFIRM");

        String canonicalArgs = McpCryptoSupport.canonicalJson(arguments);
        String argsSha256 = McpCryptoSupport.sha256Hex(canonicalArgs);
        LocalDateTime now = LocalDateTime.now();
        String approvalNo = "APR-" + now.format(NO_DATE_FORMAT) + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);

        McpApprovalRequestEntity entity = new McpApprovalRequestEntity();
        entity.setApprovalNo(approvalNo);
        entity.setStatus("PENDING");
        entity.setRequesterUserId(caller.userId() == null ? 0L : caller.userId());
        entity.setRequesterUserName(caller.userName());
        entity.setClientId(caller.clientId());
        entity.setClientName(caller.clientName());
        entity.setClientTier(caller.clientTier().name());
        entity.setToolName(toolName);
        entity.setCapabilityGroup(capabilityGroup);
        entity.setBusinessLineCode(businessLineCode);
        entity.setEnvironmentCode(environmentCode);
        entity.setArgumentsJson(canonicalArgs);
        entity.setArgumentsSha256(argsSha256);
        entity.setRiskSource(risk.riskSource());
        entity.setRiskLevel(risk.riskLevel());
        entity.setRiskReason(risk.reason());
        entity.setApprovalMode(approvalMode);
        entity.setApproverRoleCodesJson(writeList(governanceConfigService.approverRoleCodes()));
        entity.setExpiresAt(now.plusSeconds(ttlSeconds));
        approvalMapper.insert(entity);

        String approvalUrl = governanceConfigService.activeApprovalNotifier().notifyPendingApproval(entity, baseUrl);
        CompletableFuture<McpApprovalRequestEntity> waiter = new CompletableFuture<>();
        waiters.put(approvalNo, waiter);
        try {
            if (waitSeconds > 0) {
                McpApprovalRequestEntity finished = waiter.get(waitSeconds, TimeUnit.SECONDS);
                return toAwaitResult(finished, approvalUrl);
            }
        } catch (TimeoutException ignored) {
            // 超时正常回退为 PENDING_APPROVAL，由 AI 提示人工确认后凭单号回查
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // 忽略异常并读取最新数据库状态
        } finally {
            waiters.remove(approvalNo, waiter);
        }

        McpApprovalRequestEntity latest = approvalMapper.findByApprovalNo(approvalNo);
        return toAwaitResult(latest == null ? entity : latest, approvalUrl);
    }

    /**
     * 人工点击「同意执行」：校验审批权与参数指纹，原子认领并用冻结原参数直接执行。
     */
    public McpApprovalResponse approve(String approvalNo,
                                       String operatorUserName,
                                       String comment,
                                       String baseUrl,
                                       String ip) {
        approvalMapper.expireOverdue(LocalDateTime.now());
        McpApprovalRequestEntity entity = requireApproval(approvalNo);
        if (!"PENDING".equals(entity.getStatus())) {
            throw new IllegalStateException("该审批单当前状态为 " + entity.getStatus() + "，不可重复审批");
        }
        LocalDateTime now = LocalDateTime.now();
        if (entity.getExpiresAt() == null || !entity.getExpiresAt().isAfter(now)) {
            approvalMapper.expireOverdue(now);
            throw new IllegalStateException("该审批单已超过有效期，请重新发起调用");
        }
        if (!canUserApprove(entity, operatorUserName)) {
            throw new AccessDeniedException("当前账号无权审批此高风险操作");
        }
        String recomputedHash = McpCryptoSupport.sha256Hex(entity.getArgumentsJson());
        if (!McpCryptoSupport.constantTimeEquals(recomputedHash, entity.getArgumentsSha256())) {
            throw new IllegalStateException("审批单参数指纹校验不通过，拒绝执行");
        }
        int claimed = approvalMapper.claimForApproval(approvalNo, operatorUserName, trim(comment), now, now);
        if (claimed == 0) {
            throw new IllegalStateException("审批单已被处理或已过期");
        }

        String status;
        String resultJson = null;
        String errorMessage = null;
        try {
            FrozenToolExecutor executor = this.frozenToolExecutor;
            if (executor == null) {
                throw new IllegalStateException("MCP 冻结工具执行器尚未就绪");
            }
            JsonNode frozenArgs = objectMapper.readTree(entity.getArgumentsJson());
            FrozenToolResult executed = executor.executeFrozenTool(entity, frozenArgs);
            // 不把附件全文或原件分块写入审批记录。再次脱敏还会破坏分段边界和哈希。
            if (McpCapabilityCatalog.isRepositoryRead(entity.getToolName())) {
                resultJson = repositoryReceipt(executed.rawText());
            } else {
                resultJson = McpCapabilityCatalog.isIntakeAttachmentTool(entity.getToolName())
                        ? attachmentReceipt(executed.rawText())
                        : externalOutputMasker.maskExternalResult(executed.rawText(), executed.releasedSecretPaths());
            }
            status = "EXECUTED";
        } catch (Exception ex) {
            status = "EXECUTION_FAILED";
            errorMessage = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        }
        approvalMapper.finishExecution(approvalNo, status, resultJson, errorMessage);

        McpApprovalRequestEntity updated = approvalMapper.findByApprovalNo(approvalNo);
        completeWaiter(approvalNo, updated);
        if (auditService != null) {
            auditService.operation(operatorUserName, "ops:mcp-approval:approve", "APPROVE", "MCP_APPROVAL",
                    approvalNo, null, "同意执行 MCP 高风险工具 " + entity.getToolName() + "，结果：" + status,
                    "EXECUTED".equals(status) ? "SUCCESS" : "FAILED", errorMessage, ip);
        }
        return toResponse(updated, operatorUserName, baseUrl);
    }

    /**
     * 人工点击「拒绝」：标记拒绝并立即唤醒等待中的 AI 调用。
     */
    public McpApprovalResponse reject(String approvalNo,
                                      String operatorUserName,
                                      String comment,
                                      String baseUrl,
                                      String ip) {
        approvalMapper.expireOverdue(LocalDateTime.now());
        McpApprovalRequestEntity entity = requireApproval(approvalNo);
        if (!"PENDING".equals(entity.getStatus())) {
            throw new IllegalStateException("该审批单当前状态为 " + entity.getStatus() + "，无法拒绝");
        }
        if (!canUserApprove(entity, operatorUserName)) {
            throw new AccessDeniedException("当前账号无权审批此高风险操作");
        }
        int updatedRows = approvalMapper.rejectPending(approvalNo, operatorUserName, trim(comment), LocalDateTime.now());
        if (updatedRows == 0) {
            throw new IllegalStateException("审批单状态已变化，无法拒绝");
        }
        McpApprovalRequestEntity updated = approvalMapper.findByApprovalNo(approvalNo);
        completeWaiter(approvalNo, updated);
        if (auditService != null) {
            auditService.operation(operatorUserName, "ops:mcp-approval:approve", "REJECT", "MCP_APPROVAL",
                    approvalNo, null, "拒绝 MCP 高风险工具 " + entity.getToolName(), "SUCCESS", null, ip);
        }
        return toResponse(updated, operatorUserName, baseUrl);
    }

    public List<McpApprovalResponse> listForUser(String status,
                                                 String currentUserName,
                                                 boolean canViewAll,
                                                 String baseUrl) {
        approvalMapper.expireOverdue(LocalDateTime.now());
        List<McpApprovalRequestEntity> all = approvalMapper.findList(
                StringUtils.hasText(status) ? status.trim().toUpperCase(Locale.ROOT) : null,
                canViewAll ? null : null
        );
        return all.stream()
                .filter(item -> canViewAll || item.getRequesterUserName().equals(currentUserName) || canUserApprove(item, currentUserName))
                .map(item -> toResponse(item, currentUserName, baseUrl))
                .toList();
    }

    public McpApprovalResponse getDetail(String approvalNo, String currentUserName, boolean canViewAll, String baseUrl) {
        approvalMapper.expireOverdue(LocalDateTime.now());
        McpApprovalRequestEntity entity = requireApproval(approvalNo);
        if (!canViewAll && !entity.getRequesterUserName().equals(currentUserName) && !canUserApprove(entity, currentUserName)) {
            throw new AccessDeniedException("无权查看该审批单");
        }
        return toResponse(entity, currentUserName, baseUrl);
    }

    /**
     * 供外部 AI 调用内置工具 get_mcp_approval_result 回查审批单与执行结果（仅发起人本人可见）。
     */
    public Map<String, Object> pollResultForAi(McpCallerContext caller, String approvalNo, String baseUrl) {
        approvalMapper.expireOverdue(LocalDateTime.now());
        McpApprovalRequestEntity entity = requireApproval(approvalNo);
        if (caller != null && caller.isExternal()
                && !entity.getRequesterUserName().equals(caller.userName())) {
            throw new AccessDeniedException("只能查询本人发起的二次授权单");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("approvalNo", entity.getApprovalNo());
        payload.put("status", entity.getStatus());
        payload.put("toolName", entity.getToolName());
        payload.put("riskLevel", entity.getRiskLevel());
        payload.put("riskReason", entity.getRiskReason());
        payload.put("approvalUrl", WorkhubWebApprovalNotifier.buildApprovalUrl(baseUrl, entity.getApprovalNo()));
        payload.put("expiresAt", entity.getExpiresAt() == null ? null : entity.getExpiresAt().toString());
        if ("EXECUTED".equals(entity.getStatus())) {
            payload.put("decisionBy", entity.getDecisionBy());
            payload.put("result", entity.getResultJson());
        } else if ("EXECUTION_FAILED".equals(entity.getStatus())) {
            payload.put("decisionBy", entity.getDecisionBy());
            payload.put("error", entity.getErrorMessage());
        } else if ("REJECTED".equals(entity.getStatus())) {
            payload.put("decisionBy", entity.getDecisionBy());
            payload.put("decisionComment", entity.getDecisionComment());
        }
        return payload;
    }

    /** 审批单只记结果指纹，不保存源文件。重读时允许核验时间和准备动作变化。 */
    private String repositoryReceipt(String raw) throws java.io.IOException {
        JsonNode result = objectMapper.readTree(raw);
        if (result.path("revision") instanceof com.fasterxml.jackson.databind.node.ObjectNode revision) {
            revision.remove(List.of("checkedAt", "syncedAt", "syncAction"));
        }
        return "{\"repositorySha256\":\"" + McpCryptoSupport.sha256Hex(McpCryptoSupport.canonicalJson(result)) + "\"}";
    }

    String readApprovedRepository(McpCallerContext caller, String approvalNo) {
        McpApprovalRequestEntity entity = requireApproval(approvalNo);
        if (!McpCapabilityCatalog.isRepositoryRead(entity.getToolName()) || !validReceiptCaller(caller, entity)
                || entity.getResultJson() == null || !entity.getResultJson().startsWith("{\"repositorySha256\":")) {
            throw new AccessDeniedException("仓库授权无效，请重新发起读取");
        }
        try {
            FrozenToolResult result = frozenToolExecutor.executeFrozenTool(entity, objectMapper.readTree(entity.getArgumentsJson()));
            if (!McpCryptoSupport.constantTimeEquals(repositoryReceipt(result.rawText()), entity.getResultJson())) {
                throw new IllegalStateException("REVISION_CHANGED 仓库读取结果已变化，请重新发起读取");
            }
            return externalOutputMasker.maskExternalResult(result.rawText(), result.releasedSecretPaths());
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("仓库重读失败，请重新发起读取", ex);
        }
    }

    private static boolean validReceiptCaller(McpCallerContext caller, McpApprovalRequestEntity entity) {
        return "EXECUTED".equals(entity.getStatus()) && caller.isExternal()
                && Objects.equals(caller.userId(), entity.getRequesterUserId())
                && Objects.equals(caller.userName(), entity.getRequesterUserName())
                && Objects.equals(caller.clientId(), entity.getClientId())
                && caller.clientTier().name().equals(entity.getClientTier())
                && entity.getExpiresAt() != null && entity.getExpiresAt().isAfter(LocalDateTime.now())
                && McpCryptoSupport.constantTimeEquals(McpCryptoSupport.sha256Hex(entity.getArgumentsJson()),
                        entity.getArgumentsSha256());
    }

    private String attachmentReceipt(String result) {
        return "{\"responseSha256\":\"" + McpCryptoSupport.sha256Hex(result) + "\"}";
    }

    /** 历史正文审批存的是已脱敏结果，仍按通用审批结果处理。 */
    boolean hasAttachmentReceipt(Map<?, ?> poll) {
        return "EXECUTED".equals(poll.get("status"))
                && poll.get("toolName") instanceof String name && McpCapabilityCatalog.isIntakeAttachmentTool(name)
                && poll.get("result") instanceof String result && result.startsWith("{\"responseSha256\":");
    }

    /** 原发起客户端在有效期内按冻结参数重读附件并重验权限，版本或结果变化时重新申请。 */
    String readApprovedAttachment(McpCallerContext caller, String approvalNo) {
        McpApprovalRequestEntity entity = requireApproval(approvalNo);
        if (!McpCapabilityCatalog.isIntakeAttachmentTool(entity.getToolName()) || !validReceiptCaller(caller, entity)) {
            throw new AccessDeniedException("附件授权无效，请重新发起读取");
        }
        String result;
        try {
            result = frozenToolExecutor.executeFrozenTool(entity, objectMapper.readTree(entity.getArgumentsJson())).rawText();
        } catch (Exception ex) {
            throw new IllegalStateException("附件重读失败，请检查权限和附件版本", ex);
        }
        if (!McpCryptoSupport.constantTimeEquals(attachmentReceipt(result), entity.getResultJson())) {
            throw new IllegalStateException("附件结果已变化，请重新发起读取");
        }
        return result;
    }

    public boolean canUserApprove(McpApprovalRequestEntity entity, String userName) {
        if (!StringUtils.hasText(userName) || entity == null) {
            return false;
        }
        Set<String> userRoles = roleCodesForUser(userName);
        if (userRoles.contains("SUPER_ADMIN")) {
            return true;
        }
        if ("SELF_CONFIRM".equalsIgnoreCase(entity.getApprovalMode())) {
            return userName.equals(entity.getRequesterUserName());
        }
        List<String> approverRoles = readList(entity.getApproverRoleCodesJson());
        for (String role : approverRoles) {
            if (userRoles.contains(role)) {
                return true;
            }
        }
        return false;
    }

    private Set<String> roleCodesForUser(String userName) {
        SysUserEntity user = sysUserMapper.findByUserName(userName);
        if (user == null || Boolean.TRUE.equals(user.getDeleted()) || !"ACTIVE".equalsIgnoreCase(user.getStatus())) {
            return Set.of();
        }
        List<SysRoleEntity> roles = sysRoleMapper.findByUserId(user.getId());
        if (roles == null) {
            return Set.of();
        }
        return roles.stream()
                .filter(role -> Boolean.TRUE.equals(role.getEnabled()))
                .map(SysRoleEntity::getRoleCode)
                .collect(Collectors.toSet());
    }

    private McpApprovalRequestEntity requireApproval(String approvalNo) {
        if (!StringUtils.hasText(approvalNo)) {
            throw new IllegalArgumentException("审批单号不能为空");
        }
        McpApprovalRequestEntity entity = approvalMapper.findByApprovalNo(approvalNo.trim());
        if (entity == null) {
            throw new IllegalArgumentException("审批单不存在: " + approvalNo);
        }
        return entity;
    }

    private void completeWaiter(String approvalNo, McpApprovalRequestEntity entity) {
        CompletableFuture<McpApprovalRequestEntity> future = waiters.remove(approvalNo);
        if (future != null) {
            future.complete(entity);
        }
    }

    private AwaitResult toAwaitResult(McpApprovalRequestEntity entity, String approvalUrl) {
        if ("EXECUTED".equals(entity.getStatus())) {
            return new AwaitResult("EXECUTED", entity.getApprovalNo(), approvalUrl, entity.getResultJson(), null);
        }
        if ("EXECUTION_FAILED".equals(entity.getStatus())) {
            return new AwaitResult("EXECUTION_FAILED", entity.getApprovalNo(), approvalUrl, null, entity.getErrorMessage());
        }
        if ("REJECTED".equals(entity.getStatus())) {
            return new AwaitResult("REJECTED", entity.getApprovalNo(), approvalUrl, null,
                    "人工审批已拒绝" + (StringUtils.hasText(entity.getDecisionComment()) ? "：" + entity.getDecisionComment() : ""));
        }
        Map<String, Object> pendingPayload = new LinkedHashMap<>();
        pendingPayload.put("status", "PENDING_APPROVAL");
        pendingPayload.put("approvalNo", entity.getApprovalNo());
        pendingPayload.put("approvalUrl", approvalUrl);
        pendingPayload.put("toolName", entity.getToolName());
        pendingPayload.put("riskSource", entity.getRiskSource());
        pendingPayload.put("riskLevel", entity.getRiskLevel());
        pendingPayload.put("riskReason", entity.getRiskReason());
        pendingPayload.put("approvalMode", entity.getApprovalMode());
        pendingPayload.put("expiresAt", entity.getExpiresAt() == null ? null : entity.getExpiresAt().toString());
        pendingPayload.put("nextStep", "该操作已触发安全二次确认，请人工打开 approvalUrl 核对冻结参数后点击「同意执行」，确认后调用 get_mcp_approval_result(approvalNo) 获取执行结果。");
        try {
            return new AwaitResult("PENDING_APPROVAL", entity.getApprovalNo(), approvalUrl,
                    objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(pendingPayload), null);
        } catch (Exception ex) {
            return new AwaitResult("PENDING_APPROVAL", entity.getApprovalNo(), approvalUrl, pendingPayload.toString(), null);
        }
    }

    private McpApprovalResponse toResponse(McpApprovalRequestEntity entity, String currentUserName, String baseUrl) {
        boolean canApprove = "PENDING".equals(entity.getStatus()) && canUserApprove(entity, currentUserName);
        return new McpApprovalResponse(
                entity.getId(),
                entity.getApprovalNo(),
                entity.getStatus(),
                entity.getRequesterUserId(),
                entity.getRequesterUserName(),
                entity.getClientId(),
                entity.getClientName(),
                entity.getClientTier(),
                entity.getToolName(),
                entity.getCapabilityGroup(),
                entity.getBusinessLineCode(),
                entity.getEnvironmentCode(),
                entity.getArgumentsJson(),
                entity.getArgumentsSha256(),
                entity.getRiskSource(),
                entity.getRiskLevel(),
                entity.getRiskReason(),
                entity.getApprovalMode(),
                readList(entity.getApproverRoleCodesJson()),
                entity.getDecisionBy(),
                entity.getDecisionComment(),
                entity.getDecisionAt(),
                entity.getResultJson(),
                entity.getErrorMessage(),
                entity.getExpiresAt(),
                entity.getCreatedAt(),
                canApprove,
                WorkhubWebApprovalNotifier.buildApprovalUrl(baseUrl, entity.getApprovalNo()),
                businessLineNames.nameOf(entity.getBusinessLineCode())
        );
    }

    private List<String> readList(String json) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, STRING_LIST_TYPE);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private String writeList(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private static String trim(String text) {
        return text == null || text.isBlank() ? null : text.trim();
    }

    @FunctionalInterface
    public interface FrozenToolExecutor {
        FrozenToolResult executeFrozenTool(McpApprovalRequestEntity approval, JsonNode frozenArguments) throws Exception;
    }

    /** 冻结执行的原文与其中可原样返回外部 AI 的字段路径（JSON Pointer），落库前由审批服务按路径脱敏。 */
    public record FrozenToolResult(String rawText, Set<String> releasedSecretPaths) {
    }

    public record AwaitResult(
            String status,
            String approvalNo,
            String approvalUrl,
            String payloadText,
            String errorMessage
    ) {
    }
}
