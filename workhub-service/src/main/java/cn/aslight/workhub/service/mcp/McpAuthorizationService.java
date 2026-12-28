package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.attachment.AttachmentMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpToolMetadata;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.intake.WecomApprovalAttachments;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * MCP 运行时鉴权服务：按调用者角色聚合权限裁剪工具清单、复核业务线与生产环境数据隔离。
 */
@Service
public class McpAuthorizationService {

    private static final Set<String> INTAKE_ATTACHMENT_TYPES = Set.of(
            AttachmentService.INTAKE_SCREENSHOT, AttachmentService.INTAKE_ATTACHMENT, AttachmentService.INTAKE_DELIVERY_FILE);

    private final McpGovernanceConfigService governanceConfigService;
    private final McpRolePolicyService rolePolicyService;
    private final McpCapabilityCatalog capabilityCatalog;
    private final AttachmentMapper attachmentMapper;
    private final IntakeMapper intakeMapper;
    private WecomApprovalAttachments wecomAttachments;

    /** 未录入需求清单的企微审批附件的归属校验（REQ-47e72fa4 v1.3）；没装配时外部调用读不了这类附件。 */
    @Autowired(required = false)
    public void setWecomApprovalAttachments(WecomApprovalAttachments wecomAttachments) {
        this.wecomAttachments = wecomAttachments;
    }

    public McpAuthorizationService(McpGovernanceConfigService governanceConfigService,
                                   McpRolePolicyService rolePolicyService,
                                   McpCapabilityCatalog capabilityCatalog) {
        this(governanceConfigService, rolePolicyService, capabilityCatalog, null, null);
    }

    @Autowired
    public McpAuthorizationService(McpGovernanceConfigService governanceConfigService,
                                   McpRolePolicyService rolePolicyService,
                                   McpCapabilityCatalog capabilityCatalog,
                                   AttachmentMapper attachmentMapper,
                                   IntakeMapper intakeMapper) {
        this.governanceConfigService = governanceConfigService;
        this.rolePolicyService = rolePolicyService;
        this.capabilityCatalog = capabilityCatalog;
        this.attachmentMapper = attachmentMapper;
        this.intakeMapper = intakeMapper;
    }

    public McpRolePolicyService.EffectiveRoleGrant grantFor(McpCallerContext caller) {
        if (caller == null || !caller.isExternal()) {
            return null;
        }
        return rolePolicyService.evaluateForUser(caller.userId(), caller.userName(), caller.clientTier());
    }

    public boolean isToolVisible(McpCallerContext caller, String toolName) {
        if (caller == null || !caller.isExternal()) {
            return true;
        }
        if (!Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalMcpEnabled())) {
            return false;
        }
        McpRolePolicyService.EffectiveRoleGrant grant = grantFor(caller);
        return grant != null && grant.authorized() && grant.allowedTools().contains(toolName);
    }

    /**
     * 执行 tools/call 前的完整权限校验，并解析本次调用涉及的业务线与环境信息。
     */
    public AuthorizedScope authorizeToolCall(McpCallerContext caller,
                                             String toolName,
                                             JsonNode arguments,
                                             McpResourceCatalog catalog) {
        McpToolMetadata meta = capabilityCatalog.resolveOrDefault(toolName);
        if (caller == null || !caller.isExternal()) {
            return resolveScope(toolName, arguments, catalog, meta);
        }
        if (!Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalMcpEnabled())) {
            throw new AccessDeniedException("外部 MCP 开放总开关已关闭，禁止外部 AI 调用");
        }
        if (meta.internalAgentOnly()) {
            throw new AccessDeniedException("工具 " + toolName + " 仅限 WorkHub 数字员工内部调用");
        }
        if (meta.writeOperation() && !Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalWriteEnabled())) {
            throw new AccessDeniedException("当前已关闭外部 AI 写操作能力，禁止调用 " + toolName);
        }
        McpRolePolicyService.EffectiveRoleGrant grant = grantFor(caller);
        if (grant == null || !grant.authorized()) {
            // 2026-12-26 用户结论：令牌允许在没有客户端授权时创建，使用时的提示在这里给出
            throw new AccessDeniedException("当前账号所属角色未配置 MCP 客户端授权，此令牌暂时无法调用工具；请联系管理员在 MCP 角色策略里为该角色授权");
        }
        if (!grant.allowedTools().contains(toolName)) {
            throw new AccessDeniedException("当前账号所属角色未获授 MCP 工具权限: " + toolName);
        }
        return authorizeGrantedToolCall(grant, toolName, arguments, catalog, meta);
    }

    /**
     * REQ-f28567e3：平台任务轮次每次调用工具前的授权，按 @ 的人（发起人）的角色判定，不看「外部 MCP 开放」总开关和外部写操作开关
     * （接入渠道有自己的开关，平台任务轮次也没有写工具）。写工具和内部专用工具直接拒绝；发起人和归属人的角色都必须获授这个工具
     * （同事借不到分身主人没有的权限，归属人被收回的权限别人也用不到）；然后按发起人的 grant 走与外部调用相同的一段校验：
     * 需求附件的归属、代码读取的业务线与环境、业务线与生产环境、数据库与服务器目标。
     * 归属人的 grant 只用来看这个工具有没有获授，不用来放宽或收紧数据范围。
     */
    public AuthorizedScope authorizeImTurnToolCall(McpRolePolicyService.EffectiveRoleGrant requesterGrant,
                                                   McpRolePolicyService.EffectiveRoleGrant ownerGrant,
                                                   String toolName,
                                                   JsonNode arguments,
                                                   McpResourceCatalog catalog) {
        McpToolMetadata meta = capabilityCatalog.resolveOrDefault(toolName);
        if (meta.internalAgentOnly()) {
            throw new AccessDeniedException("工具 " + toolName + " 仅限 WorkHub 数字员工内部调用");
        }
        if (meta.writeOperation()) {
            throw new AccessDeniedException("平台任务轮次仅允许使用只读工具，禁止调用 " + toolName);
        }
        if (requesterGrant == null || !requesterGrant.authorized() || !requesterGrant.allowedTools().contains(toolName)) {
            throw new AccessDeniedException("@ 的人所属角色未获授 MCP 工具权限: " + toolName);
        }
        if (ownerGrant == null || !ownerGrant.authorized() || !ownerGrant.allowedTools().contains(toolName)) {
            throw new AccessDeniedException("数字分身归属人所属角色未获授 MCP 工具权限: " + toolName);
        }
        return authorizeGrantedToolCall(requesterGrant, toolName, arguments, catalog, meta);
    }

    /** 角色获授之后的调用校验：附件归属、代码读取的业务线与环境、其余工具的业务线与环境及目标范围。外部调用方与平台任务轮次共用。 */
    private AuthorizedScope authorizeGrantedToolCall(McpRolePolicyService.EffectiveRoleGrant grant,
                                                    String toolName,
                                                    JsonNode arguments,
                                                    McpResourceCatalog catalog,
                                                    McpToolMetadata meta) {
        if (McpCapabilityCatalog.isIntakeAttachmentTool(toolName)) {
            return authorizeIntakeAttachment(grant, meta, arguments);
        }
        if (McpCapabilityCatalog.isRepositoryRead(toolName)) {
            // 不允许用无关的 targetKey、businessLine 或 environment 替换实际仓库的授权范围。
            String archive = McpRepositoryReader.documentLine(catalog, arguments);
            String line = archive == null ? codeArg(arguments, "businessLineCode") : archive;
            String env = codeArg(arguments, "environmentCode");
            if (line != null && !grant.allowsBusinessLine(line)
                    || env != null && (!grant.allowsEnvironment(env)
                    || !grant.allowProdEnv() && catalog != null && catalog.environments().stream()
                        .anyMatch(item -> env.equalsIgnoreCase(item.code()) && item.production()))) {
                throw new AccessDeniedException("无权读取该业务线或环境的代码");
            }
            return new AuthorizedScope(meta.capabilityGroup().name(), line, env);
        }
        AuthorizedScope scope = resolveScope(toolName, arguments, catalog, meta);
        enforceDataScope(grant, toolName, arguments, catalog, scope);
        return scope;
    }

    /** 附件的授权和风控范围只取自所属需求或所属企微审批，忽略调用方附加的业务线、环境及目标资源。 */
    private AuthorizedScope authorizeIntakeAttachment(McpRolePolicyService.EffectiveRoleGrant grant,
                                                      McpToolMetadata meta,
                                                      JsonNode arguments) {
        if (attachmentMapper == null || intakeMapper == null) {
            throw new AccessDeniedException("需求附件权限服务尚未就绪");
        }
        long attachmentId = positiveId(arguments, "attachmentId");
        boolean download = McpCapabilityCatalog.INTAKE_ATTACHMENT_DOWNLOAD_TOOL.equals(meta.toolName());
        Long intakeId = arguments.hasNonNull("intakeId") ? positiveId(arguments, "intakeId") : null;
        String approvalCode = textArg(arguments, "approvalCode");
        requireOwnerLocator(download, intakeId, approvalCode);
        AttachmentEntity attachment = attachmentMapper.findById(attachmentId);
        if (WecomApprovalAttachments.owns(attachment)) {
            return authorizeWecomApprovalAttachment(meta, attachment, intakeId, approvalCode);
        }
        if (approvalCode != null) {
            throw new IllegalArgumentException("附件不属于该审批编号");
        }
        requireIntakeAttachment(attachment, intakeId);
        IntakeRecordEntity intake = intakeMapper.findById(attachment.getBizId());
        if (intake == null || !grant.allowsBusinessLine(intake.getBusinessLineCode())) {
            throw new AccessDeniedException("无权读取该需求附件");
        }
        return new AuthorizedScope(meta.capabilityGroup().name(), intake.getBusinessLineCode(), null);
    }

    /**
     * 未录入需求清单的企微审批附件（REQ-47e72fa4 v1.3）：没有业务线，授权范围与回退查同步表同一口径——
     * 角色获授该工具（前面已校验），企微审批导入与该审批模板仍启用，传了审批编号时还要对得上。
     */
    private AuthorizedScope authorizeWecomApprovalAttachment(McpToolMetadata meta, AttachmentEntity attachment,
                                                             Long intakeId, String approvalCode) {
        if (intakeId != null) {
            throw new IllegalArgumentException("附件不属于当前需求");
        }
        if (wecomAttachments == null) {
            throw new AccessDeniedException("企微审批附件权限服务尚未就绪");
        }
        wecomAttachments.require(attachment, approvalCode);
        return new AuthorizedScope(meta.capabilityGroup().name(), null, null);
    }

    /**
     * 归属参数（REQ-47e72fa4 v1.3）：原件下载必须明确指定归属，需求附件传 intakeId、
     * 未录入需求清单的企微审批附件传 approvalCode，二选一；读正文时两者都可以不传，但不能同时传。
     */
    static void requireOwnerLocator(boolean download, Long intakeId, String approvalCode) {
        if (intakeId != null && approvalCode != null || download && intakeId == null && approvalCode == null) {
            throw new IllegalArgumentException("intakeId 与 approvalCode 必须且只能填写一个");
        }
    }

    /** 与需求详情的三类附件保持一致。待办截图的业务 ID 指向待办，不能作为需求 ID 使用。 */
    static void requireIntakeAttachment(AttachmentEntity entity, Long intakeId) {
        if (entity == null || entity.getBizType() == null || !INTAKE_ATTACHMENT_TYPES.contains(entity.getBizType())
                || entity.getBizId() == null || entity.getBizId() <= 0
                || (intakeId != null && !intakeId.equals(entity.getBizId()))) {
            throw new IllegalArgumentException("附件不属于当前需求");
        }
    }

    private static long positiveId(JsonNode arguments, String name) {
        String value = textArg(arguments, name);
        if (value == null) {
            throw new IllegalArgumentException("MCP 参数缺少字段：" + name);
        }
        try {
            long id = Long.parseLong(value);
            if (id > 0) {
                return id;
            }
        } catch (NumberFormatException ignored) {
            // 统一返回参数名，不回显输入内容。
        }
        throw new IllegalArgumentException("MCP 参数必须是正整数：" + name);
    }

    /**
     * 为外部调用者过滤 list_mcp_targets 目录，确保不可见业务线与未授权生产资源不暴露。
     */
    public McpResourceCatalog filterCatalogForCaller(McpCallerContext caller, McpResourceCatalog fullCatalog) {
        if (caller == null || !caller.isExternal() || fullCatalog == null) {
            return fullCatalog;
        }
        return filterCatalogForGrant(grantFor(caller), fullCatalog);
    }

    /**
     * REQ-f28567e3：按一个角色获授过滤目录，外部调用方与平台任务轮次共用。角色看不到的业务线、环境、数据库与服务器目标不出现；
     * 未授权的 grant 得到空目录。平台任务轮次传的是 @ 的人的 grant。
     */
    public McpResourceCatalog filterCatalogForGrant(McpRolePolicyService.EffectiveRoleGrant grant,
                                                    McpResourceCatalog fullCatalog) {
        if (fullCatalog == null) {
            return null;
        }
        if (grant == null || !grant.authorized()) {
            return new McpResourceCatalog(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of());
        }
        List<McpResourceCatalog.BusinessLine> lines = fullCatalog.businessLines().stream()
                .filter(line -> grant.allowsBusinessLine(line.code()))
                .toList();
        List<McpResourceCatalog.Environment> envs = fullCatalog.environments().stream()
                .filter(env -> grant.allowsEnvironment(env.code()))
                .toList();
        List<McpResourceCatalog.DatabaseTarget> dbs = fullCatalog.databaseTargets().stream()
                .filter(db -> allowsTarget(grant, db.publicResource(), db.businessLineCodes(), db.environmentCode()))
                .toList();
        List<McpResourceCatalog.ServerTarget> servers = fullCatalog.serverTargets().stream()
                .filter(server -> allowsTarget(grant, server.publicResource(), server.businessLineCodes(), server.environmentCode()))
                .toList();
        // K8s 目标不是公共资源：角色看得到它的业务线与环境才出现
        List<McpResourceCatalog.KubernetesTarget> kubernetes = fullCatalog.kubernetesTargets().stream()
                .filter(target -> allowsTarget(grant, false, target.businessLineCodes(), target.environmentCode()))
                .toList();
        return new McpResourceCatalog(lines, envs, dbs, servers, fullCatalog.knowledge(), fullCatalog.gitlab(), kubernetes);
    }

    private void enforceDataScope(McpRolePolicyService.EffectiveRoleGrant grant,
                                  String toolName,
                                  JsonNode arguments,
                                  McpResourceCatalog catalog,
                                  AuthorizedScope scope) {
        if (!grant.allowsEnvironment(scope.environmentCode())) {
            throw new AccessDeniedException("当前角色未获授生产环境访问权限（环境: " + scope.environmentCode() + "）");
        }
        if (catalog == null) {
            return;
        }
        String targetKey = textArg(arguments, "targetKey");
        if (StringUtils.hasText(targetKey)) {
            McpResourceCatalog.DatabaseTarget db = catalog.databaseTargets().stream()
                    .filter(item -> item.key().equals(targetKey))
                    .findFirst()
                    .orElse(null);
            if (db != null) {
                if (!allowsTarget(grant, db.publicResource(), db.businessLineCodes(), db.environmentCode())) {
                    throw new AccessDeniedException("当前角色无权访问数据库目标: " + targetKey);
                }
                return;
            }
            McpResourceCatalog.ServerTarget server = catalog.serverTargets().stream()
                    .filter(item -> item.key().equals(targetKey))
                    .findFirst()
                    .orElse(null);
            if (server != null) {
                if (!allowsTarget(grant, server.publicResource(), server.businessLineCodes(), server.environmentCode())) {
                    throw new AccessDeniedException("当前角色无权访问服务器目标: " + targetKey);
                }
                return;
            }
            McpResourceCatalog.KubernetesTarget kubernetes = kubernetesTarget(catalog, targetKey);
            if (kubernetes != null) {
                if (!allowsTarget(grant, false, kubernetes.businessLineCodes(), kubernetes.environmentCode())) {
                    throw new AccessDeniedException("当前角色无权访问 K8s 目标: " + targetKey);
                }
                return;
            }
        }
        if (StringUtils.hasText(scope.businessLineCode()) && !grant.allowsBusinessLine(scope.businessLineCode())) {
            throw new AccessDeniedException("当前角色无权访问业务线: " + catalog.businessLineLabel(scope.businessLineCode()));
        }
    }

    private boolean allowsTarget(McpRolePolicyService.EffectiveRoleGrant grant,
                                 boolean publicResource,
                                 List<String> targetBusinessLines,
                                 String environment) {
        if (!grant.allowsEnvironment(environment)) {
            return false;
        }
        if (publicResource || grant.allowAllBusinessLines()) {
            return true;
        }
        if (targetBusinessLines == null || targetBusinessLines.isEmpty()) {
            return false;
        }
        for (String code : targetBusinessLines) {
            if (grant.allowsBusinessLine(code)) {
                return true;
            }
        }
        return false;
    }

    private AuthorizedScope resolveScope(String toolName,
                                         JsonNode arguments,
                                         McpResourceCatalog catalog,
                                         McpToolMetadata meta) {
        String businessLineCode = null;
        String environmentCode = null;

        String rawLine = textArg(arguments, "businessLine");
        if (!StringUtils.hasText(rawLine)) {
            rawLine = textArg(arguments, "businessLineCode");
        }
        if (StringUtils.hasText(rawLine) && catalog != null) {
            businessLineCode = resolveBusinessLineCode(catalog, rawLine);
        } else if (StringUtils.hasText(rawLine)) {
            businessLineCode = rawLine.trim().toUpperCase(Locale.ROOT);
        }

        String rawEnv = textArg(arguments, "environment");
        if (!StringUtils.hasText(rawEnv)) {
            rawEnv = textArg(arguments, "environmentCode");
        }
        if (StringUtils.hasText(rawEnv)) {
            environmentCode = rawEnv.trim().toUpperCase(Locale.ROOT);
        }

        String targetKey = textArg(arguments, "targetKey");
        if (StringUtils.hasText(targetKey) && catalog != null) {
            McpResourceCatalog.DatabaseTarget db = catalog.databaseTargets().stream()
                    .filter(item -> item.key().equals(targetKey))
                    .findFirst()
                    .orElse(null);
            if (db != null) {
                if (environmentCode == null) {
                    environmentCode = db.environmentCode();
                }
                if (businessLineCode == null && db.businessLineCodes() != null && !db.businessLineCodes().isEmpty()) {
                    businessLineCode = db.businessLineCodes().get(0);
                }
            } else {
                McpResourceCatalog.ServerTarget server = catalog.serverTargets().stream()
                        .filter(item -> item.key().equals(targetKey))
                        .findFirst()
                        .orElse(null);
                if (server != null) {
                    if (environmentCode == null) {
                        environmentCode = server.environmentCode();
                    }
                    if (businessLineCode == null && server.businessLineCodes() != null && !server.businessLineCodes().isEmpty()) {
                        businessLineCode = server.businessLineCodes().get(0);
                    }
                } else {
                    McpResourceCatalog.KubernetesTarget kubernetes = kubernetesTarget(catalog, targetKey);
                    if (kubernetes != null) {
                        if (environmentCode == null) {
                            environmentCode = kubernetes.environmentCode();
                        }
                        if (businessLineCode == null && !kubernetes.businessLineCodes().isEmpty()) {
                            businessLineCode = kubernetes.businessLineCodes().get(0);
                        }
                    }
                }
            }
        }
        return new AuthorizedScope(meta.capabilityGroup().name(), businessLineCode, environmentCode);
    }

    private static McpResourceCatalog.KubernetesTarget kubernetesTarget(McpResourceCatalog catalog, String targetKey) {
        return catalog.kubernetesTargets().stream()
                .filter(item -> item.key().equals(targetKey))
                .findFirst()
                .orElse(null);
    }

    private String resolveBusinessLineCode(McpResourceCatalog catalog, String input) {
        String normalized = input.trim();
        for (McpResourceCatalog.BusinessLine line : catalog.businessLines()) {
            if (normalized.equalsIgnoreCase(line.code())
                    || normalized.equalsIgnoreCase(line.name())
                    || (line.gitlabGroupName() != null && normalized.equalsIgnoreCase(line.gitlabGroupName()))) {
                return line.code();
            }
        }
        return normalized.toUpperCase(Locale.ROOT);
    }

    private static String codeArg(JsonNode arguments, String field) {
        String value = textArg(arguments, field);
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    private static String textArg(JsonNode arguments, String field) {
        if (arguments == null || !arguments.isObject()) {
            return null;
        }
        JsonNode value = arguments.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text == null || text.isBlank() ? null : text.trim();
    }

    public record AuthorizedScope(
            String capabilityGroup,
            String businessLineCode,
            String environmentCode
    ) {
    }
}
