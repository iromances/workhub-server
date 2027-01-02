package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.runtime.WorkhubPaths;
import cn.aslight.workhub.service.agent.AgentChatProgress;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.aslight.workhub.dao.project.BusinessLineAccessConfigMapper;
import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.mcp.db.AgentQueryException;
import cn.aslight.workhub.mcp.db.DatabaseDiagnosticService;
import cn.aslight.workhub.mcp.kubernetes.KubernetesConnection;
import cn.aslight.workhub.mcp.kubernetes.KubernetesDiagnosticService;
import cn.aslight.workhub.mcp.runtime.WorkhubGuides;
import cn.aslight.workhub.mcp.tool.McpInputSchema;
import cn.aslight.workhub.mcp.tool.McpToolRegistry;
import cn.aslight.workhub.mcp.tool.ToolAnnotations;
import cn.aslight.workhub.model.mcp.McpApprovalRequestEntity;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpCapabilityGroup;
import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.model.intake.IntakeSummaryResponse;
import cn.aslight.workhub.model.project.BusinessLineAccessConfigEntity;
import cn.aslight.workhub.model.ops.BusinessLogSearchRequest;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.attachment.AttachmentTextExtractionService;
import cn.aslight.workhub.service.collaboration.A2aTools;
import cn.aslight.workhub.service.collaboration.CollaborationTools;
import cn.aslight.workhub.service.im.ImOwnerNotifier;
import cn.aslight.workhub.service.im.ImTurnToolPolicy;
import cn.aslight.workhub.service.intake.GitlabRepositoryService;
import cn.aslight.workhub.service.intake.IntakeService;
import cn.aslight.workhub.service.ops.BusinessLogSearchService;
import cn.aslight.workhub.service.ops.PatrolSeverityStandardService;
import cn.aslight.workhub.model.project.BusinessLineLabels;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * HTTP-hosted MCP runtime backed by the live WorkHub resource catalog.
 */
@Service
public class McpRuntimeService {

    private static final Logger log = LoggerFactory.getLogger(McpRuntimeService.class);

    private static final String LATEST_PROTOCOL_VERSION = "2025-11-25";
    /** 新版协议（2026-07-28）：没有 initialize 握手，每个请求在 _meta 里带协议版本。 */
    private static final String MODERN_PROTOCOL_VERSION = "2026-07-28";
    /** 旧版协议：靠 initialize 握手建立连接的版本。 */
    private static final List<String> LEGACY_PROTOCOL_VERSIONS = List.of(
            LATEST_PROTOCOL_VERSION,
            "2025-06-18",
            "2025-03-26"
    );
    private static final Set<String> SUPPORTED_PROTOCOL_VERSIONS = Set.of(
            "2026-07-28",
            LATEST_PROTOCOL_VERSION,
            "2025-06-18",
            "2025-03-26"
    );
    /** 对外披露的受支持版本，新版在前。 */
    private static final List<String> DISCLOSED_PROTOCOL_VERSIONS = List.of(
            MODERN_PROTOCOL_VERSION,
            LATEST_PROTOCOL_VERSION,
            "2025-06-18",
            "2025-03-26"
    );
    private static final String META_PREFIX = "io.modelcontextprotocol/";
    private static final String META_PROTOCOL_VERSION = META_PREFIX + "protocolVersion";
    private static final String META_CLIENT_CAPABILITIES = META_PREFIX + "clientCapabilities";
    private static final String META_SERVER_INFO = META_PREFIX + "serverInfo";
    private static final String SERVER_NAME = "workhub-http-mcp-runtime";
    private static final String SERVER_VERSION = "0.2.0";
    private static final Set<String> MODERN_METHODS = Set.of("server/discover", "tools/list", "tools/call", "ping");
    /** accessEndpoints 带登录凭据的工具；登录凭据只在这些工具的结果里原样返回外部 AI。 */
    private static final Set<String> LOGIN_CREDENTIAL_TOOLS = Set.of(
            "get_business_line_context", "get_business_line_test_context", "get_requirement_test_context");
    /** Jenkins 任务与构建的查询结果：fullName 是任务的完整路径（如 folder/job），不是人名，外部脱敏不按人名处理。 */
    private static final Set<String> JENKINS_JOB_TOOLS = Set.of("list_jenkins_jobs", "get_jenkins_job", "get_jenkins_build");
    /** REQ-2f35ccc2 沿组织关系的写工具：汇报会话里不列出，调用也拒绝。 */
    private static final Set<String> ORG_WRITE_TOOLS = Set.of("assign_subordinate_task", "report_to_superior");
    /** REQ-79894896：发起 A2A 委派的工具，A2A 回报会话里不列出也调不到。 */
    private static final String A2A_DELEGATE_TOOL = "delegate_a2a_task";
    /** 新版 server/discover 的缓存提示（毫秒）。 */
    static final long DISCOVER_TTL_MS = 3_600_000;
    /** 新版 tools/list 的缓存提示（毫秒）。 */
    static final long TOOLS_LIST_TTL_MS = 300_000;
    private static final String SERVER_INSTRUCTIONS = """
            WorkHub 提供受控的需求、业务线、本地代码工作区、数据库和服务器只读诊断工具。业务代码统一位于 the configured repository root/{gitlabGroupName}。员工读取业务代码需提供 businessLineCode、environmentCode、projectPath 和相对 path，指定需求时同时传 intakeId。每次核对远端 SHA，连续读取同仓库时回传 expectedSha，若版本改变需重读相关证据。涉及业务线排查或测试时，必须先确认业务线、环境和分支：开始排查先调 get_troubleshooting_context，一次取得业务线、各仓库的读取分支与提交、库和服务器目标、日志范围；生产日志排查首选 search_business_logs 实时查询受控日志范围（来源为 ELK 或华为云 LTS，由该业务线环境的预警范围决定），要看有哪几类错误、各发生多少次时加 view=clustered，并核对响应里的 view 字段是 clustered、countKind 是 EXACT 还是 SAMPLE；服务器日志作为补充，尤其在生产服务器需要 SSH 隧道时；部署在 K8s 上的应用见 kubernetesTargets，用 get_k8s_workload_status 取状态与 podRef，再用 list_k8s_events、read_k8s_pod_logs 只读查看，只能读目标里登记过的工作负载；查库前先调 describe_business_schema 取表清单、列和注释，不要用 SHOW、DESC 或查 information_schema 试探；数据库只允许只读 SQL，查询结果和日志结果会在服务端脱敏；目录和文本文件仅通过 list_server_directory/read_server_file 在统一 allowedLogPaths 范围内只读访问，默认 /mnt，空白名单关闭，其他目录必须先经用户明确授权后配置，AI 不得自行扩展；不得执行所读取脚本；不得尝试绕过资源白名单、时间、行数与字节限制、路径限制或安全策略。
            """.strip();

    private final McpResourceService mcpResourceService;
    private final IntakeService intakeService;
    private final GitlabRepositoryService gitlabRepositoryService;
    private final BusinessLineAccessConfigMapper businessLineAccessConfigMapper;
    private final BusinessLogSearchService businessLogSearchService;
    private final McpIntakeAttachmentReader attachmentReader;
    private final McpCryptoService mcpCryptoService;
    private final ObjectMapper objectMapper;
    private RepositoryFileService repositoryFileService;
    private McpRepositoryReader repositoryReader;
    private ObjectProvider<CollaborationTools> collaboration;
    private AgentDatabaseGateway agentDatabases;

    @Autowired
    void setAgentDatabases(@org.springframework.context.annotation.Lazy AgentDatabaseGateway agentDatabases) {
        this.agentDatabases = agentDatabases;
    }

    @Autowired
    void setCollaborationTools(ObjectProvider<CollaborationTools> collaboration) {
        this.collaboration = collaboration;
    }

    private ImTurnToolPolicy imTurnToolPolicy;
    private ImOwnerNotifier imOwnerNotifier;

    /**
     * REQ-f28567e3：平台任务轮次的有效工具集合（只读白名单 ∩ @ 的人与归属人的角色获授，外加转达归属人）由它判定，
     * 工具清单与调用校验共用；未装配时不按平台任务轮次限制。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setImTurnToolPolicy(ImTurnToolPolicy imTurnToolPolicy) {
        this.imTurnToolPolicy = imTurnToolPolicy;
    }

    private cn.aslight.workhub.service.agent.PlatformAgentToolPolicy platformAgentToolPolicy;

    /**
     * REQ-d3447596：平台数字员工上非归属人发起的轮次只开放只读与查询类工具，有效集合由它判定，
     * 工具清单与调用校验共用；未装配时不按这条规则限制。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPlatformAgentToolPolicy(cn.aslight.workhub.service.agent.PlatformAgentToolPolicy policy) {
        this.platformAgentToolPolicy = policy;
    }

    /** REQ-f28567e3：notify_agent_owner 由 Agent 接入的通知服务装配；未装配时 tools/list 不出现该工具。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setImOwnerNotifier(ImOwnerNotifier imOwnerNotifier) {
        this.imOwnerNotifier = imOwnerNotifier;
    }

    @Autowired
    public void setRepositoryReader(McpRepositoryReader repositoryReader) {
        this.repositoryReader = repositoryReader;
    }

    private cn.aslight.workhub.service.intake.WorkhubDocumentStore platformDocuments;

    @Autowired
    public void configureDocumentArchive(cn.aslight.workhub.service.intake.WorkhubDocumentStore store,
            @org.springframework.beans.factory.annotation.Value("${workhub.mcp.repository-read-roots:}") String roots) {
        platformDocuments = java.util.Arrays.stream(roots.split("[,;]"))
                .map(String::trim).anyMatch("@workhub-docs"::equals) ? store : null;
    }


    public McpRuntimeService(McpResourceService mcpResourceService,
                             IntakeService intakeService,
                             GitlabRepositoryService gitlabRepositoryService) {
        this(mcpResourceService, intakeService, gitlabRepositoryService, null, null, null, null, null);
    }

    public McpRuntimeService(McpResourceService mcpResourceService,
                             IntakeService intakeService,
                             GitlabRepositoryService gitlabRepositoryService,
                             BusinessLineAccessConfigMapper businessLineAccessConfigMapper) {
        this(mcpResourceService, intakeService, gitlabRepositoryService,
                businessLineAccessConfigMapper, null, null, null, null);
    }

    public McpRuntimeService(McpResourceService mcpResourceService,
                             IntakeService intakeService,
                             GitlabRepositoryService gitlabRepositoryService,
                             BusinessLineAccessConfigMapper businessLineAccessConfigMapper,
                             BusinessLogSearchService businessLogSearchService) {
        this(mcpResourceService, intakeService, gitlabRepositoryService,
                businessLineAccessConfigMapper, businessLogSearchService, null, null, null);
    }

    @Autowired
    public McpRuntimeService(McpResourceService mcpResourceService,
                             IntakeService intakeService,
                             GitlabRepositoryService gitlabRepositoryService,
                             BusinessLineAccessConfigMapper businessLineAccessConfigMapper,
                             BusinessLogSearchService businessLogSearchService,
                             AttachmentService attachmentService,
                             AttachmentTextExtractionService attachmentTextExtractionService,
                             McpCryptoService mcpCryptoService) {
        this.mcpResourceService = mcpResourceService;
        this.intakeService = intakeService;
        this.gitlabRepositoryService = gitlabRepositoryService;
        this.businessLineAccessConfigMapper = businessLineAccessConfigMapper;
        this.businessLogSearchService = businessLogSearchService;
        this.mcpCryptoService = mcpCryptoService;
        this.objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.attachmentReader = attachmentService == null || attachmentTextExtractionService == null ? null
                : new McpIntakeAttachmentReader(attachmentService, attachmentTextExtractionService, objectMapper);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRepositoryFileService(RepositoryFileService repositoryFileService) {
        this.repositoryFileService = repositoryFileService;
    }

    private McpK8sService kubernetesService;

    /** REQ-78c9b901：K8s 只读诊断工具由 K8s 目标服务装配；未装配时 tools/list 不出现相关工具。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setKubernetesService(McpK8sService kubernetesService) {
        this.kubernetesService = kubernetesService;
    }

    private cn.aslight.workhub.service.system.IntegrationQueryService integrationQueryService;

    /** 系统集成只读查询工具由查询服务装配；未装配时 tools/list 不出现相关工具。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setIntegrationQueryService(cn.aslight.workhub.service.system.IntegrationQueryService integrationQueryService) {
        this.integrationQueryService = integrationQueryService;
    }

    private cn.aslight.workhub.integration.wecom.WecomRobotMessageSender wecomRobotMessageSender;

    /** 数字员工企微机器人发送工具由发送组件装配；未装配时 tools/list 不出现该工具。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWecomRobotMessageSender(cn.aslight.workhub.integration.wecom.WecomRobotMessageSender wecomRobotMessageSender) {
        this.wecomRobotMessageSender = wecomRobotMessageSender;
    }

    private cn.aslight.workhub.service.agent.AgentMemoryService agentMemoryService;

    /** REQ-5e0a9e11 T-06：数字员工平台记忆工具由记忆服务装配；未装配时 tools/list 不出现 memory_save/memory_delete。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAgentMemoryService(cn.aslight.workhub.service.agent.AgentMemoryService agentMemoryService) {
        this.agentMemoryService = agentMemoryService;
    }

    private cn.aslight.workhub.service.agent.AgentChatBridgeService agentChatBridgeService;

    /** REQ-5e0a9e11 T-13：对话驱动闭环工具（定时与工单）由桥接服务装配；未装配时 tools/list 不出现相关工具。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAgentChatBridgeService(cn.aslight.workhub.service.agent.AgentChatBridgeService agentChatBridgeService) {
        this.agentChatBridgeService = agentChatBridgeService;
    }

    private cn.aslight.workhub.service.agent.AgentOrganizationService agentOrganizationService;

    /** REQ-2f35ccc2：读组织关系与读下属报告两个工具由组织关系服务装配；未装配时 tools/list 不出现。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAgentOrganizationService(cn.aslight.workhub.service.agent.AgentOrganizationService agentOrganizationService) {
        this.agentOrganizationService = agentOrganizationService;
    }

    private cn.aslight.workhub.service.agent.AgentOrgTasks agentOrgTasks;

    /** REQ-2f35ccc2：派发、汇报与任务列表三个工具由组织任务服务装配；未装配时 tools/list 不出现。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAgentOrgTasks(cn.aslight.workhub.service.agent.AgentOrgTasks agentOrgTasks) {
        this.agentOrgTasks = agentOrgTasks;
    }

    /** REQ-79894896：A2A 任务会话的工具限于服务放行清单，回报会话不能发起委派；延迟注入，未装配时不受约束。 */
    private cn.aslight.workhub.service.agent.A2aTasks a2aTasks;

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    public void setA2aTasks(cn.aslight.workhub.service.agent.A2aTasks a2aTasks) {
        this.a2aTasks = a2aTasks;
    }

    /** REQ-79894896：五个 A2A 委派工具由委派服务装配；延迟注入，未装配或委派开关关闭时 tools/list 不出现。 */
    private cn.aslight.workhub.service.collaboration.A2aDelegations a2aDelegations;
    private cn.aslight.workhub.service.collaboration.A2aProperties a2aProperties;
    private cn.aslight.workhub.service.collaboration.CollaborationSwitches collaborationSwitches;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    public void setA2aDelegations(cn.aslight.workhub.service.collaboration.A2aDelegations a2aDelegations) {
        this.a2aDelegations = a2aDelegations;
    }

    /** REQ-79894896：委派开关（a2aDelegation 与三个协作开关）决定是否登记 A2A 委派工具。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setA2aSwitches(cn.aslight.workhub.service.collaboration.A2aProperties a2aProperties,
                               cn.aslight.workhub.service.collaboration.CollaborationSwitches collaborationSwitches) {
        this.a2aProperties = a2aProperties;
        this.collaborationSwitches = collaborationSwitches;
    }

    private cn.aslight.workhub.service.agent.AgentReportToolService agentReportToolService;

    /** REQ-c051a911：正式报告工具 submit_report 由报告工具服务装配；未装配时 tools/list 不出现。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAgentReportToolService(cn.aslight.workhub.service.agent.AgentReportToolService agentReportToolService) {
        this.agentReportToolService = agentReportToolService;
    }

    private cn.aslight.workhub.service.agent.AgentTestCaseResultToolService agentTestCaseResultToolService;

    /** REQ-e28a2785：测试结果回写工具 report_test_case_results；未装配时 tools/list 不出现。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAgentTestCaseResultToolService(
            cn.aslight.workhub.service.agent.AgentTestCaseResultToolService agentTestCaseResultToolService) {
        this.agentTestCaseResultToolService = agentTestCaseResultToolService;
    }

    private cn.aslight.workhub.service.agent.AgentMonitorToolService agentMonitorToolService;

    /** REQ-c051a911：业务监测正式批次工具 run_business_monitor；未装配时 tools/list 不出现。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAgentMonitorToolService(cn.aslight.workhub.service.agent.AgentMonitorToolService agentMonitorToolService) {
        this.agentMonitorToolService = agentMonitorToolService;
    }

    private cn.aslight.workhub.service.agent.AgentDeliveryVerificationService agentDeliveryService;

    /** REQ-c051a911：代码交付核验工具 submit_delivery；未装配时 tools/list 不出现。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAgentDeliveryService(cn.aslight.workhub.service.agent.AgentDeliveryVerificationService agentDeliveryService) {
        this.agentDeliveryService = agentDeliveryService;
    }

    private cn.aslight.workhub.service.agent.AgentDeliverableService agentDeliverableService;

    /** REQ-5e0a9e11 T-15：交付物通道工具由交付服务装配；未装配时 tools/list 不出现 submit_deliverable。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAgentDeliverableService(cn.aslight.workhub.service.agent.AgentDeliverableService agentDeliverableService) {
        this.agentDeliverableService = agentDeliverableService;
    }

    private cn.aslight.workhub.service.intake.RepositoryBlameService repositoryBlameService;

    /** REQ-2c66af44 v2.2：仓库提交归属工具 repository_blame 由查询服务装配；未装配时 tools/list 不出现。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRepositoryBlameService(cn.aslight.workhub.service.intake.RepositoryBlameService repositoryBlameService) {
        this.repositoryBlameService = repositoryBlameService;
    }

    private PatrolSeverityStandardService severityStandards;

    @org.springframework.beans.factory.annotation.Autowired
    public void setSeverityStandards(PatrolSeverityStandardService severityStandards) {
        this.severityStandards = severityStandards;
    }

    private TroubleshootingContextService troubleshootingContextService;

    /** REQ-a365eca5：排查上下文工具由服务装配；未装配时 tools/list 不出现 get_troubleshooting_context。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTroubleshootingContextService(TroubleshootingContextService troubleshootingContextService) {
        this.troubleshootingContextService = troubleshootingContextService;
    }

    private java.util.function.Function<McpResourceCatalog, DatabaseDiagnosticService> schemaServiceFactory;

    /** 测试用来替换数据字典服务；不设置时按当前目录新建，连接方式与 run_readonly_query 相同。 */
    void setSchemaServiceFactory(java.util.function.Function<McpResourceCatalog, DatabaseDiagnosticService> schemaServiceFactory) {
        this.schemaServiceFactory = schemaServiceFactory;
    }

    private McpAuthorizationService mcpAuthorizationService;
    private McpRiskGovernanceService mcpRiskGovernanceService;
    private McpApprovalService mcpApprovalService;
    private McpExternalOutputMasker mcpExternalOutputMasker;
    private McpGovernanceConfigService mcpGovernanceConfigService;
    private McpAuditLogger gatewayAuditLogger;
    private final ThreadLocal<McpCallerContext> frozenCallerOverride = new ThreadLocal<>();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMcpAuthorizationService(McpAuthorizationService mcpAuthorizationService) {
        this.mcpAuthorizationService = mcpAuthorizationService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMcpRiskGovernanceService(McpRiskGovernanceService mcpRiskGovernanceService) {
        this.mcpRiskGovernanceService = mcpRiskGovernanceService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMcpApprovalService(McpApprovalService mcpApprovalService) {
        this.mcpApprovalService = mcpApprovalService;
        if (mcpApprovalService != null) {
            mcpApprovalService.registerFrozenToolExecutor(this::executeFrozenApprovedTool);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMcpExternalOutputMasker(McpExternalOutputMasker mcpExternalOutputMasker) {
        this.mcpExternalOutputMasker = mcpExternalOutputMasker;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMcpGovernanceConfigService(McpGovernanceConfigService mcpGovernanceConfigService) {
        this.mcpGovernanceConfigService = mcpGovernanceConfigService;
    }

    private McpWecomApprovalFallback wecomApprovalFallback;

    /** REQ-47e72fa4：未收录企微审批的附件归属校验，由附件服务装配。未装配时这类附件经 MCP 读不了。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWecomApprovalAttachments(cn.aslight.workhub.service.intake.WecomApprovalAttachments wecomAttachments) {
        if (attachmentReader != null) {
            attachmentReader.wire(wecomAttachments);
        }
    }

    /** REQ-47e72fa4：需求清单未命中审批编号时回退读企微审批单；未装配时读需求工具的行为不变。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWecomApprovalFallback(McpWecomApprovalFallback wecomApprovalFallback) {
        this.wecomApprovalFallback = wecomApprovalFallback;
    }

    void setGatewayAuditLogger(McpAuditLogger gatewayAuditLogger) {
        this.gatewayAuditLogger = gatewayAuditLogger;
    }

    public String handle(String rawRequest) {
        try {
            return objectMapper.writeValueAsString(handle(objectMapper.readTree(rawRequest)));
        } catch (IOException ex) {
            throw new IllegalArgumentException("MCP 请求不是合法 JSON", ex);
        }
    }

    public HttpResponse handleHttp(String rawRequest, String protocolVersionHeader) {
        return handleHttp(rawRequest, protocolVersionHeader, null, null);
    }

    /**
     * 处理 Streamable HTTP MCP 消息。请求返回 JSON-RPC 对象，通知或响应返回 202 空响应。
     * 同一个端点服务两代协议：请求的 params._meta 带 io.modelcontextprotocol/ 键时按新版（2026-07-28）处理，
     * 其余按旧版（initialize 握手）处理，两代的行为互不影响。
     */
    public HttpResponse handleHttp(String rawRequest, String protocolVersionHeader,
                                   String mcpMethodHeader, String mcpNameHeader) {
        JsonNode message;
        try {
            message = objectMapper.readTree(rawRequest);
        } catch (IOException ex) {
            return jsonErrorResponse(400, null, -32700, "MCP 请求不是合法 JSON");
        }
        if (message == null || !message.isObject() || !"2.0".equals(message.path("jsonrpc").asText())) {
            return jsonErrorResponse(400, message == null ? null : message.get("id"), -32600, "无效的 JSON-RPC 请求");
        }
        boolean modern = isModern(message);
        if (!modern && protocolVersionHeader != null
                && !protocolVersionHeader.isBlank()
                && !SUPPORTED_PROTOCOL_VERSIONS.contains(protocolVersionHeader.trim())) {
            return jsonErrorResponse(400, message.get("id"), -32602,
                    "不支持的 MCP 协议版本：" + protocolVersionHeader.trim());
        }
        if (!message.has("id")) {
            if (message.hasNonNull("method") || message.has("result") || message.has("error")) {
                return new HttpResponse(202, null);
            }
            return jsonErrorResponse(400, null, -32600, "无效的 JSON-RPC 通知或响应");
        }
        if (modern) {
            HttpResponse rejected = validateModernRequest(message, protocolVersionHeader, mcpMethodHeader, mcpNameHeader);
            if (rejected != null) {
                return rejected;
            }
        }
        return new HttpResponse(200, writeJson(handle(message, modern)));
    }

    /** 请求的 params._meta 带任一 io.modelcontextprotocol/ 键即为新版请求；旧版请求的 _meta 可能有 progressToken，不以此判定。 */
    static boolean isModern(JsonNode request) {
        JsonNode meta = request == null ? NullNode.getInstance() : request.path("params").path("_meta");
        if (!meta.isObject()) {
            return false;
        }
        java.util.Iterator<String> names = meta.fieldNames();
        while (names.hasNext()) {
            if (names.next().startsWith(META_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 新版请求的校验顺序（2026-07-28 规范）：请求头与 _meta 的协议版本一致、_meta 必填字段齐全、
     * 版本受支持、Mcp-Method 与 Mcp-Name 请求头与正文一致、方法已实现。旧版的请求头预检对新版请求不生效。
     */
    private HttpResponse validateModernRequest(JsonNode message, String protocolVersionHeader,
                                               String mcpMethodHeader, String mcpNameHeader) {
        JsonNode id = message.get("id");
        JsonNode meta = message.path("params").path("_meta");
        JsonNode metaVersion = meta.get(META_PROTOCOL_VERSION);
        String header = protocolVersionHeader == null ? "" : protocolVersionHeader.trim();
        if (header.isEmpty()) {
            return jsonErrorResponse(400, id, -32020, "请求头不匹配：缺少 MCP-Protocol-Version");
        }
        if (metaVersion != null && metaVersion.isTextual() && !header.equals(metaVersion.asText())) {
            return jsonErrorResponse(400, id, -32020,
                    "请求头不匹配：MCP-Protocol-Version 与 _meta 中的协议版本不一致");
        }
        if (metaVersion == null || !metaVersion.isTextual()) {
            return jsonErrorResponse(400, id, -32602, "MCP 请求的 _meta 缺少必填字段：" + META_PROTOCOL_VERSION);
        }
        if (!meta.has(META_CLIENT_CAPABILITIES)) {
            return jsonErrorResponse(400, id, -32602, "MCP 请求的 _meta 缺少必填字段：" + META_CLIENT_CAPABILITIES);
        }
        if (!MODERN_PROTOCOL_VERSION.equals(metaVersion.asText())) {
            return jsonErrorResponse(400, id, -32022, "不支持的 MCP 协议版本：" + metaVersion.asText(),
                    Map.of("supported", DISCLOSED_PROTOCOL_VERSIONS, "requested", metaVersion.asText()));
        }
        String method = message.path("method").asText();
        if (mcpMethodHeader == null || !method.equals(mcpMethodHeader.trim())) {
            return jsonErrorResponse(400, id, -32020, "请求头不匹配：Mcp-Method 与请求方法不一致");
        }
        if ("tools/call".equals(method)) {
            String name = message.path("params").path("name").asText(null);
            String headerName = decodeHeaderValue(mcpNameHeader);
            if (name == null || headerName == null || !name.equals(headerName)) {
                return jsonErrorResponse(400, id, -32020, "请求头不匹配：Mcp-Name 与请求中的工具名不一致");
            }
        }
        if (!MODERN_METHODS.contains(method)) {
            return jsonErrorResponse(404, id, -32601, "不支持的 MCP 方法：" + method);
        }
        return null;
    }

    /** Mcp-Name 可以用 Base64 哨兵格式（=?base64?…?=）编码；编码非法时返回 null，按不匹配处理。 */
    private static String decodeHeaderValue(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (!trimmed.startsWith("=?base64?") || !trimmed.endsWith("?=") || trimmed.length() < 11) {
            return trimmed;
        }
        try {
            return new String(java.util.Base64.getDecoder().decode(trimmed.substring(9, trimmed.length() - 2)),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public JsonNode handle(JsonNode request) {
        return handle(request, isModern(request));
    }

    private JsonNode handle(JsonNode request, boolean modern) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", request == null || !request.has("id") ? NullNode.getInstance() : request.get("id"));
        try {
            if (request == null || !request.isObject() || !"2.0".equals(request.path("jsonrpc").asText())) {
                throw new IllegalArgumentException("无效的 JSON-RPC 请求");
            }
            if (!request.has("id")) {
                throw new IllegalArgumentException("MCP 请求缺少 id");
            }
            String method = request.path("method").asText();
            JsonNode params = request.path("params");
            response.set("result", switch (method) {
                case "initialize" -> initializeResult(params);
                case "ping" -> modern ? modernResult() : objectMapper.createObjectNode();
                case "server/discover" -> {
                    if (!modern) {
                        throw new UnsupportedOperationException("不支持的 MCP 方法：" + method);
                    }
                    yield discoverResult();
                }
                case "tools/list" -> modern ? modernToolsListResult() : toolsListResult();
                case "tools/call" -> {
                    // 未知工具是协议错误（-32602），不是工具执行结果；参数缺失同样按协议错误返回。
                    if (!registry().contains(requireText(params, "name"))) {
                        throw new IllegalArgumentException("未知 MCP 工具：" + requireText(params, "name"));
                    }
                    yield toolsCallResult(params, modern);
                }
                default -> throw new UnsupportedOperationException("不支持的 MCP 方法：" + method);
            });
        } catch (Exception ex) {
            response.set("error", errorNode(ex));
        }
        return response;
    }

    private ObjectNode initializeResult(JsonNode params) {
        String requestedVersion = requireText(params, "protocolVersion");
        // 旧版规范：请求的版本不受支持时返回服务端支持的版本，由客户端决定是否继续。
        String negotiated = LEGACY_PROTOCOL_VERSIONS.contains(requestedVersion) ? requestedVersion : LATEST_PROTOCOL_VERSION;
        ObjectNode result = objectMapper.createObjectNode();
        result.put("protocolVersion", negotiated);
        ObjectNode capabilities = objectMapper.createObjectNode();
        capabilities.set("tools", objectMapper.createObjectNode());
        result.set("capabilities", capabilities);
        result.set("serverInfo", serverInfo());
        result.put("instructions", SERVER_INSTRUCTIONS);
        return result;
    }

    private ObjectNode serverInfo() {
        ObjectNode serverInfo = objectMapper.createObjectNode();
        serverInfo.put("name", SERVER_NAME);
        serverInfo.put("version", SERVER_VERSION);
        return serverInfo;
    }

    private ObjectNode serverInfoMeta() {
        ObjectNode meta = objectMapper.createObjectNode();
        meta.set(META_SERVER_INFO, serverInfo());
        return meta;
    }

    /** 新版请求的结果都以 resultType 开头，并在 _meta 里带服务端信息。 */
    private ObjectNode modernResult() {
        ObjectNode result = objectMapper.createObjectNode();
        result.put("resultType", "complete");
        result.set("_meta", serverInfoMeta());
        return result;
    }

    private ObjectNode discoverResult() {
        ObjectNode result = modernResult();
        ArrayNode supported = objectMapper.createArrayNode();
        DISCLOSED_PROTOCOL_VERSIONS.forEach(supported::add);
        result.set("supportedVersions", supported);
        ObjectNode capabilities = objectMapper.createObjectNode();
        capabilities.set("tools", objectMapper.createObjectNode());
        result.set("capabilities", capabilities);
        result.put("instructions", SERVER_INSTRUCTIONS);
        result.put("ttlMs", DISCOVER_TTL_MS);
        result.put("cacheScope", "public");
        return result;
    }

    private ObjectNode toolsListResult() {
        ObjectNode result = objectMapper.createObjectNode();
        result.set("tools", visibleToolsForCurrentCaller());
        return result;
    }

    /** 新版规范要求 tools/list 带缓存提示；外部身份调用按角色动态裁剪，必须标为 private 防缓存串权。 */
    private ObjectNode modernToolsListResult() {
        ObjectNode result = modernResult();
        McpCallerContext caller = currentCaller();
        result.set("tools", visibleToolsForCurrentCaller());
        result.put("ttlMs", TOOLS_LIST_TTL_MS);
        result.put("cacheScope", caller.isExternal() || turnToken() != null ? "private" : "public");
        return result;
    }

    private String turnToken() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes servlet
                ? servlet.getRequest().getParameter("turn") : null;
    }

    /**
     * 按轮次令牌限定的工具范围，工具清单与调用校验共用这一个结果；空表示不按轮次限制。
     * 受控协作轮次只许用协作白名单；REQ-f28567e3：平台任务轮次只许用有效集合里的工具（白名单 ∩ @ 的人与归属人的角色获授，外加转达归属人）。
     * 协作的判断在前，平台任务轮次不关联协作执行，两者互不影响。平台任务轮次另外带着两个角色的获授，调用时按 @ 的人的 grant 授权。
     * REQ-d3447596：平台数字员工上非归属人发起的普通轮次只许用只读与查询类工具（{@code readOnlyUse} 为真），排在上面两种之后。
     */
    private record TurnRestriction(boolean collaboration, Set<String> tools, ImTurnToolPolicy.ImTurnTools imTurn,
                                   boolean readOnlyUse) {
        boolean contains(String tool) { return tools.contains(tool); }
    }

    private Optional<TurnRestriction> restrictedTools(McpCallerContext caller) {
        if (caller.isExternal()) return Optional.empty();
        String token = turnToken();
        if (token == null) return Optional.empty();
        if (collaboration != null) {
            var tools = collaboration.getIfAvailable();
            if (tools != null) {
                var controlled = tools.restrictedTools(token);
                if (controlled.isPresent()) return controlled.map(allowed -> new TurnRestriction(true, allowed, null, false));
            }
        }
        var im = imTurnToolPolicy == null ? Optional.<ImTurnToolPolicy.ImTurnTools>empty() : imTurnToolPolicy.restrictedTools(token);
        if (im.isPresent()) return im.map(scope -> new TurnRestriction(false, scope.tools(), scope, false));
        var readOnlyUse = platformAgentToolPolicy == null ? Optional.<Set<String>>empty() : platformAgentToolPolicy.restrictedTools(token);
        return readOnlyUse.map(tools -> new TurnRestriction(false, tools, null, true));
    }

    /** REQ-79894896：A2A 任务会话只能用服务放行的平台工具。返回空表示当前请求不在 A2A 任务会话里。 */
    private Optional<Set<String>> a2aToolAllowance() {
        if (a2aTasks == null) return Optional.empty();
        String token = turnToken();
        return token == null ? Optional.empty() : a2aTasks.toolAllowance(token);
    }

    /** REQ-79894896：A2A 回报会话只读，不能发起委派。 */
    private boolean a2aReportConversation() {
        if (a2aTasks == null) return false;
        String token = turnToken();
        return token != null && a2aTasks.reportConversation(token);
    }

    /** REQ-79894896：当前轮次能否发起委派（普通对话，或未纳管的定时轮次）。回报会话另由 a2aReportConversation 排除。 */
    private boolean a2aDelegatable() {
        return a2aDelegations == null || a2aDelegations.delegatable(turnToken());
    }

    private static final String CHAT_PROGRESS = "report_chat_progress";

    private boolean canReportProgress(McpCallerContext caller) {
        return caller.isEmployee() && chatProgress != null && chatProgress.canReport(turnToken(),caller.clientId());
    }

    private ArrayNode visibleToolsForCurrentCaller() {
        ArrayNode all = registry().listTools();
        McpCallerContext caller = currentCaller();
        var restricted = restrictedTools(caller);
        var a2a = a2aToolAllowance();
        ArrayNode filtered = objectMapper.createArrayNode();
        for (JsonNode tool : all) {
            String toolName = tool.path("name").asText();
            if (CHAT_PROGRESS.equals(toolName) && !canReportProgress(caller)) continue;
            // 同一轮既受平台员工权限限制又属于 A2A 时，工具只取两份清单的交集。
            if (a2a.isPresent() && !a2a.get().contains(toolName)) continue;
            if (restricted.isPresent()) {
                var limit = restricted.get();
                // 受控协作轮次只列协作白名单里的协作工具；平台任务轮次（REQ-f28567e3）与平台数字员工的其他使用者（REQ-d3447596）
                // 只列有效集合里的工具，与调用校验是同一个集合。
                if (limit.contains(toolName) && (!limit.collaboration() || CollaborationTools.PERMISSION.containsKey(toolName))) {
                    filtered.add(tool);
                }
                continue;
            }
            if (A2A_DELEGATE_TOOL.equals(toolName) && a2aReportConversation()) continue;
            // REQ-79894896：五个 A2A 委派工具只属于数字员工的对话轮次：外部调用者看不到；delegate_a2a_task 只在能发起委派的轮次里列出。
            if (A2aTools.ALL.contains(toolName) && (caller.isExternal()
                    || A2A_DELEGATE_TOOL.equals(toolName) && !a2aDelegatable())) continue;
            if (CollaborationTools.PERMISSION.containsKey(toolName)) continue;
            // REQ-f28567e3：notify_agent_owner 只在平台任务轮次里列出（走上面的白名单），其余轮次不出现，调用侧同样拒绝。
            if (ImTurnToolPolicy.NOTIFY_OWNER_TOOL.equals(toolName)) continue;
            // REQ-2f35ccc2：汇报会话只读，派发与汇报两个工具不列出（调用侧同样拒绝）。
            if (ORG_WRITE_TOOLS.contains(toolName) && agentOrgTasks != null && agentOrgTasks.reportConversation()) continue;
            if (!caller.isExternal() || (mcpAuthorizationService != null && mcpAuthorizationService.isToolVisible(caller, toolName))) {
                filtered.add(tool);
            }
        }
        return filtered;
    }

    /** 数字员工 CLI 运行时按此清单放开平台 MCP 工具，AI 依据职责描述自行选择。 */
    public List<String> toolNames() {
        List<String> names = new ArrayList<>();
        registry().listTools().forEach(node -> {
            String name = node.path("name").asText();
            if (!CollaborationTools.PERMISSION.containsKey(name) && !ImTurnToolPolicy.NOTIFY_OWNER_TOOL.equals(name)) names.add(name);
        });
        return List.copyOf(names);
    }

    /**
     * REQ-79894896：A2A 服务可放行的只读工具。能力目录登记为非写操作，且当前已登记可用；
     * 页面的候选清单与服务端保存时的校验都以它为准。
     */
    public List<Map<String, String>> a2aReadOnlyTools() {
        if (a2aCatalog == null) return List.of();
        List<Map<String, String>> tools = new ArrayList<>();
        var registry = registry();
        for (var meta : a2aCatalog.allTools()) {
            // 写操作与数字员工内部专用工具（组织关系、定时、报告等）都不向外部任务放行。
            if (meta.writeOperation() || meta.internalAgentOnly() || !registry.contains(meta.toolName())) continue;
            tools.add(Map.of("name", meta.toolName(), "description", meta.displayName()));
        }
        return List.copyOf(tools);
    }

    private cn.aslight.workhub.service.mcp.McpCapabilityCatalog a2aCatalog;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setA2aCapabilityCatalog(cn.aslight.workhub.service.mcp.McpCapabilityCatalog a2aCatalog) {
        this.a2aCatalog = a2aCatalog;
    }

    private AgentChatProgress chatProgress;

    @org.springframework.beans.factory.annotation.Autowired
    void setChatProgress(@org.springframework.context.annotation.Lazy AgentChatProgress progress) {
        chatProgress = progress;
    }

    /** 过程服务不可用时，调用方仍收到原工具的结果或错误。 */
    private AgentChatProgress.Call observeStart(String name) {
        if (chatProgress == null || turnToken() == null) return null;
        try {
            return chatProgress.startMcp(name, turnToken());
        } catch (RuntimeException unavailable) {
            log.warn("MCP 会话过程暂不可用");
            return null;
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.agent.AgentChatControl chatControl;

    private ObjectNode toolsCallResult(JsonNode params, boolean modern) {
        ObjectNode result = modern ? modernResult() : objectMapper.createObjectNode();
        ArrayNode content = objectMapper.createArrayNode();
        ObjectNode text = objectMapper.createObjectNode();
        text.put("type", "text");
        McpCallerContext caller = currentCaller();
        String name = null;
        String auditRiskLevel = "LOW";
        String auditFailureDecision = "ERROR";
        long startedAt = System.currentTimeMillis();
        long authorizedAt = 0;
        long riskDoneAt = 0;
        JsonNode arguments = null;
        boolean executing = false;
        AgentChatProgress.Call observed = null;
        boolean returned = false;
        McpAuthorizationService.AuthorizedScope authorizedScope = null;
        try {
            name = requireText(params, "name");
            arguments = params.path("arguments");
            if (CHAT_PROGRESS.equals(name) && !canReportProgress(caller))
                throw new AccessDeniedException("仅限当前普通会话报告进展");
            // 列表裁剪不能代替调用校验。外部身份不得凭 turn 取得协作授权。
            var restricted = restrictedTools(caller);
            // REQ-79894896：A2A 任务会话只放行清单内的工具；A2A 回报会话不能发起委派。列表裁剪不能代替调用校验。
            var a2a = a2aToolAllowance();
            if (A2aTools.ALL.contains(name) && caller.isExternal()) {
                auditRiskLevel = "HIGH";
                auditFailureDecision = "DENIED";
                throw new AccessDeniedException("A2A 委派工具仅限数字员工在对话轮次内调用");
            }
            if (a2a.isPresent() && !a2a.get().contains(name)) {
                throw new AccessDeniedException("A2A 任务轮次未放行此工具");
            }
            if (A2A_DELEGATE_TOOL.equals(name) && a2aReportConversation()) {
                throw new AccessDeniedException("A2A 回报会话内不能再发起委派");
            }
            if (CollaborationTools.PERMISSION.containsKey(name)) {
                if (restricted.isEmpty() || !restricted.get().contains(name)) {
                    // 在通用授权和风控之前拒绝，外部审计仍按内部协作工具的风险等级记录。
                    auditRiskLevel = "HIGH";
                    auditFailureDecision = "DENIED";
                    throw new AccessDeniedException("仅限已授权的内部协作轮次");
                }
            } else if (restricted.isPresent() && restricted.get().readOnlyUse() && !restricted.get().contains(name)) {
                // REQ-d3447596：平台数字员工的其他使用者只能用只读与查询类工具；固定文案，数字员工照常回复，不中断轮次。
                auditRiskLevel = "HIGH";
                auditFailureDecision = "DENIED";
                throw new AccessDeniedException(platformAgentToolPolicy.denialText(name));
            } else if (restricted.isPresent() && (restricted.get().collaboration() || !restricted.get().contains(name))) {
                // 受控协作轮次只许用协作工具；平台任务轮次（REQ-f28567e3）只许用有效集合里的工具，与 tools/list 共用 restrictedTools 的同一个判断。
                if (restricted.get().collaboration()) throw new AccessDeniedException("受控轮次禁止调用此工具");
                throw new ImTurnDeniedException(imTurnToolPolicy.denialText(restricted.get().imTurn(), name));
            }
            // REQ-f28567e3：平台任务轮次每次调用都按 @ 的人的角色过授权与风控，不通过的在执行之前拒绝。
            // REQ-d3447596：平台数字员工的其他使用者只按上面的集合裁剪，不走平台任务的授权与风控。
            if (restricted.isPresent() && restricted.get().imTurn() != null) {
                authorizeImTurnCall(caller, restricted.get().imTurn(), name, arguments);
            }
            if (caller.isExternal()) {
                if (McpCapabilityCatalog.INTAKE_ATTACHMENT_DOWNLOAD_TOOL.equals(name)) {
                    auditRiskLevel = "HIGH";
                }
                if (mcpAuthorizationService == null) {
                    throw new org.springframework.security.access.AccessDeniedException("外部 MCP 权限服务尚未就绪");
                }
                authorizedScope = mcpAuthorizationService.authorizeToolCall(caller, name, arguments, currentCatalog());
                authorizedAt = System.currentTimeMillis();
                validateRequiredArguments(name, arguments);
                if (mcpRiskGovernanceService != null) {
                    String canonicalArgs = McpCryptoSupport.canonicalJson(arguments);
                    McpRiskGovernanceService.RiskEvaluation risk = mcpRiskGovernanceService.evaluate(
                            caller,
                            name,
                            authorizedScope.capabilityGroup(),
                            authorizedScope.businessLineCode(),
                            authorizedScope.environmentCode(),
                            canonicalArgs
                    );
                    riskDoneAt = System.currentTimeMillis();
                    if ("DENY".equals(risk.action())) {
                        String reason = risk.reason() == null ? "调用触发安全风控红线，已被拒绝" : risk.reason();
                        long finishedAt = System.currentTimeMillis();
                        CallTiming timing = callTiming(startedAt, authorizedAt, riskDoneAt, 0, finishedAt, false);
                        recordExternalAudit(caller, name, authorizedScope, "DENIED", risk.riskLevel(), null,
                                "FAILED", finishedAt - startedAt, reason, null, timing, 0);
                        logToolCall("failed", caller, name, arguments, finishedAt - startedAt, 0, timing);
                        text.put("text", reason);
                        result.put("isError", true);
                        content.add(text);
                        result.set("content", content);
                        return result;
                    }
                    if ("REQUIRE_APPROVAL".equals(risk.action())) {
                        if (mcpApprovalService == null) {
                            throw new IllegalStateException("该调用需人工二次授权，但审批服务尚未就绪");
                        }
                        McpApprovalService.AwaitResult awaitResult = mcpApprovalService.createAndAwait(
                                caller,
                                name,
                                authorizedScope.capabilityGroup(),
                                authorizedScope.businessLineCode(),
                                authorizedScope.environmentCode(),
                                arguments,
                                risk,
                                resolveCurrentBaseUrl()
                        );
                        boolean executed = "EXECUTED".equals(awaitResult.status());
                        boolean accepted = executed || "PENDING_APPROVAL".equals(awaitResult.status());
                        if (executed && McpCapabilityCatalog.isIntakeAttachmentTool(name)) {
                            text.put("text", mcpApprovalService.readApprovedAttachment(caller, awaitResult.approvalNo()));
                        } else if (executed && McpCapabilityCatalog.isRepositoryRead(name)) {
                            text.put("text", mcpApprovalService.readApprovedRepository(caller, awaitResult.approvalNo()));
                        } else if (accepted) {
                            text.put("text", awaitResult.payloadText() == null ? "" : awaitResult.payloadText());
                        } else {
                            text.put("text", awaitResult.errorMessage() == null ? "人工二次授权未通过" : awaitResult.errorMessage());
                            result.put("isError", true);
                        }
                        long finishedAt = System.currentTimeMillis();
                        // 工具在审批服务里执行，本线程量不到执行耗时，记 -1。
                        CallTiming timing = callTiming(startedAt, authorizedAt, riskDoneAt, finishedAt, finishedAt, true);
                        recordExternalAudit(caller, name, authorizedScope, awaitResult.status(), risk.riskLevel(),
                                awaitResult.approvalNo(), accepted ? "SUCCEEDED" : "FAILED",
                                finishedAt - startedAt, awaitResult.errorMessage(), null, timing, utf8Length(text.path("text").asText()));
                        logToolCall(executed ? "completed" : "failed", caller, name, arguments, finishedAt - startedAt,
                                utf8Length(text.path("text").asText()), timing);
                        content.add(text);
                        result.set("content", content);
                        return result;
                    }
                }
            }
            boolean employeeDatabase = employeeDatabaseCall(caller, name);
            // 旧共享令牌携带 turn 不能降级到普通数据库访问，也不能写入员工的执行过程。
            if (employeeDatabase && (!caller.isEmployee() || agentDatabases == null || turnToken() == null)) {
                throw new AgentQueryException(AgentQueryException.Reason.AGENT_ACCESS_DENIED);
            }
            if (chatControl != null && caller.isEmployee() && turnToken() != null) {
                String correction = chatControl.beforeTool(turnToken(), caller.clientId(), name);
                if (correction != null) {
                    text.put("text", correction);
                    content.add(text);
                    result.set("content", content);
                    result.put("isError", true);
                    return result;
                }
            }
            if (!caller.isExternal() && !CHAT_PROGRESS.equals(name)) observed = observeStart(name);
            executing = true;
            Object outcome = employeeDatabase && "run_readonly_query".equals(name)
                    ? agentDatabases.execute(caller, turnToken(), this::currentCatalog,
                            requireText(arguments, "targetKey"), requireText(arguments, "profileKey"), requireText(arguments, "sql"))
                    : registry().call(name, arguments);
            returned = true;
            long executedAt = System.currentTimeMillis();
            if (chatControl != null && caller.isEmployee() && turnToken() != null
                    && outcome instanceof Map<?,?> map && "DENIED".equals(map.get("status"))) {
                chatControl.denyTool(turnToken(), caller.clientId(), name, "ACCESS_DENIED", "操作未通过权限检查，已停止后续操作。请核对授权。");
            }
            String rendered = renderToolResult(caller, name, outcome);
            long finishedAt = System.currentTimeMillis();
            long duration = finishedAt - startedAt;
            long resultBytes = utf8Length(rendered);
            CallTiming timing = callTiming(startedAt, authorizedAt, riskDoneAt, executedAt, finishedAt, false);
            logToolCall("completed", caller, name, arguments, duration, resultBytes, timing);
            if (caller.isExternal()) {
                recordExternalAudit(caller, name, authorizedScope, "ALLOWED", auditRiskLevel, null, "SUCCEEDED", duration, null,
                        revisionOf(outcome), timing, resultBytes);
            }
            text.put("text", rendered);
            if (observed != null) {
                try { observed.completed(outcome); }
                catch (RuntimeException unavailable) { log.warn("MCP 会话过程结果未记录"); }
            }
        } catch (Exception ex) {
            try {
                if (observed != null) observed.failed(ex, returned);
                else if (!executing && !caller.isExternal() && ex instanceof AccessDeniedException
                        && chatProgress != null && turnToken() != null) chatProgress.deniedMcp(name, turnToken());
            } catch (RuntimeException unavailable) { log.warn("MCP 会话过程错误未记录"); }
            long finishedAt = System.currentTimeMillis();
            long duration = finishedAt - startedAt;
            if (!CHAT_PROGRESS.equals(name) && chatControl != null && caller.isEmployee() && turnToken() != null) {
                String reason = ex instanceof AccessDeniedException ? "操作未通过权限检查，已停止后续操作。请核对授权。"
                        : ex instanceof AgentQueryException query ? switch (query.reason()) {
                            case AGENT_ACCESS_DENIED -> "业务数据查询未通过访问校验，已停止后续操作。请核对授权与数据源配置。";
                            case MASKED_SOURCE_REQUIRED -> "受限数据源不可用，已停止后续操作。请管理员检查数据源配置。";
                            case QUERY_NOT_ALLOWED -> "查询不符合只读规则，已停止后续操作。请核对允许查询的字段和范围。";
                            case MASKING_FAILED -> "无法安全返回数据，已停止后续操作。请管理员检查脱敏配置。";
                            default -> null;
                        } : null;
                if (reason != null) {
                    String code = ex instanceof AgentQueryException query ? query.reason().name() : "ACCESS_DENIED";
                    chatControl.denyTool(turnToken(), caller.clientId(), name, code, reason);
                }
            }
            String msg = ex.getMessage() == null ? "MCP 工具执行失败" : ex.getMessage();
            // 平台任务轮次的授权拒绝发生在执行之前，文案里没有 SQL、连接或单元格内容，数据库工具的调用也原样返回，数字员工好转述。
            if (employeeDatabaseCall(caller, name) && !(ex instanceof AgentQueryException)
                    && !(ex instanceof ImTurnDeniedException)) {
                msg = new AgentQueryException(ex instanceof AccessDeniedException
                        ? AgentQueryException.Reason.AGENT_ACCESS_DENIED : AgentQueryException.Reason.MASKING_FAILED).getMessage();
            }
            CallTiming timing = callTiming(startedAt, authorizedAt, riskDoneAt, executing ? finishedAt : 0, finishedAt, false);
            logToolCall("failed", caller, name, arguments, duration, 0, timing);
            if (caller.isExternal()) {
                recordExternalAudit(caller, name, authorizedScope, auditFailureDecision, auditRiskLevel, null, "FAILED", duration, msg,
                        null, timing, 0);
            }
            text.put("text", msg);
            result.put("isError", true);
        }
        content.add(text);
        result.set("content", content);
        return result;
    }

    /**
     * REQ-f28567e3：平台任务轮次每次调用工具都按 @ 的人（发起人）的角色授权，再看风控规则；不看「外部 MCP 开放」总开关。
     * 数据范围只按发起人的 grant 判定。需要人工二次授权的调用在会话里没法审批，按拒绝处理，不生成审批单。
     * 通过时返回本次调用的授权范围；不通过抛 {@link ImTurnDeniedException}，调用不会执行到工具。
     */
    private McpAuthorizationService.AuthorizedScope authorizeImTurnCall(McpCallerContext caller,
                                                                       ImTurnToolPolicy.ImTurnTools im,
                                                                       String name,
                                                                       JsonNode arguments) {
        McpAuthorizationService.AuthorizedScope scope = null;
        // 转达归属人不读任何数据，登记为内部专用的写工具，不走开放能力的授权；风控规则照看。
        if (!ImTurnToolPolicy.NOTIFY_OWNER_TOOL.equals(name)) {
            if (mcpAuthorizationService == null) {
                throw new ImTurnDeniedException("会话里暂时不能通过数字分身使用工具：授权服务尚未就绪，没有执行「" + name
                        + "」。请到 WorkHub 里操作。");
            }
            try {
                scope = mcpAuthorizationService.authorizeImTurnToolCall(im.requesterGrant(), im.ownerGrant(), name,
                        arguments, currentCatalog());
            } catch (AccessDeniedException denied) {
                throw new ImTurnDeniedException("会话里没有执行「" + name + "」：" + denied.getMessage()
                        + "。会话里的查询按 @ 的人所属角色的授权范围判定，需要更大的范围请联系管理员授权，或到 WorkHub 里操作。", denied);
            }
        }
        if (mcpRiskGovernanceService == null) {
            throw new ImTurnDeniedException("会话里暂时不能通过数字分身使用工具：风控服务尚未就绪，没有执行「" + name
                    + "」。请到 WorkHub 里操作。");
        }
        McpRiskGovernanceService.RiskEvaluation risk = mcpRiskGovernanceService.evaluateForImTurn(caller, name,
                scope == null ? McpCapabilityGroup.INTERNAL_AGENT_ONLY.name() : scope.capabilityGroup(),
                scope == null ? null : scope.businessLineCode(),
                scope == null ? null : scope.environmentCode(),
                McpCryptoSupport.canonicalJson(arguments));
        if (!"ALLOW".equals(risk.action())) {
            throw new ImTurnDeniedException(imRiskDenial(risk));
        }
        return scope;
    }

    /** 平台任务轮次被风控挡住时的文案：说明被哪条规则挡住、这类操作要在 WorkHub 里做。原因过长时截断，不回显参数。 */
    private static String imRiskDenial(McpRiskGovernanceService.RiskEvaluation risk) {
        String reason = risk.reason() == null || risk.reason().isBlank()
                ? "" : "原因：" + clipForIm(risk.reason().trim()) + "。";
        String rule = risk.matchedCode() == null || risk.matchedCode().isBlank() ? "" : "（规则 " + risk.matchedCode() + "）";
        if ("REQUIRE_APPROVAL".equals(risk.action())) {
            return "这次操作需要人工二次授权，会话里不做审批，所以没有执行。" + reason + rule + "请到 WorkHub 里发起并完成授权后再操作。";
        }
        return "这次操作被 WorkHub 的风控规则拦下，没有执行。" + reason + rule + "请在 WorkHub 里按规范操作，或联系管理员确认这条规则。";
    }

    private static String clipForIm(String text) {
        return text.length() <= 200 ? text : text.substring(0, 200) + "…";
    }

    /** 平台任务轮次授权阶段的拒绝：文案是给数字员工转述给群里的人的，不含 SQL、连接或单元格内容，所以数据库工具的调用也原样返回。 */
    private static final class ImTurnDeniedException extends AccessDeniedException {
        ImTurnDeniedException(String message) {
            super(message);
        }

        ImTurnDeniedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private String renderToolResult(McpCallerContext caller, String name, Object outcome) throws IOException {
        // 附件在分页前对整体脱敏。对分块再次执行文本正则会导致字节损坏或分页不一致。
        if (outcome instanceof McpIntakeAttachmentReader.Reply reply) {
            return renderText(reply.fields());
        }
        String rendered = renderText(outcome);
        if (!caller.isExternal() || mcpExternalOutputMasker == null) {
            return rendered;
        }
        String masked = mcpExternalOutputMasker.maskExternalResult(rendered, releasedOutputPaths(name, outcome, caller));
        if (McpCapabilityCatalog.APPROVAL_RESULT_TOOL.equals(name) && outcome instanceof Map<?, ?> poll
                && "EXECUTED".equals(poll.get("status")) && poll.get("toolName") instanceof String approvedName
                && (McpCapabilityCatalog.isRepositoryRead(approvedName) || mcpApprovalService.hasAttachmentReceipt(poll))) {
            ObjectNode response = (ObjectNode) objectMapper.readTree(masked);
            String approvalNo = (String) poll.get("approvalNo");
            response.put("result", McpCapabilityCatalog.isRepositoryRead(approvedName)
                    ? mcpApprovalService.readApprovedRepository(caller, approvalNo)
                    : mcpApprovalService.readApprovedAttachment(caller, approvalNo));
            return renderText(response);
        }
        return masked;
    }

    private McpApprovalService.FrozenToolResult executeFrozenApprovedTool(McpApprovalRequestEntity approval, JsonNode frozenArguments) {
        McpCallerContext.ClientTier tier = "EXTERNAL_CLOUD_AI".equalsIgnoreCase(approval.getClientTier())
                ? McpCallerContext.ClientTier.EXTERNAL_CLOUD_AI
                : McpCallerContext.ClientTier.INTERNAL_CLIENT;
        McpCallerContext requester = new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH,
                tier,
                approval.getRequesterUserId(),
                approval.getRequesterUserName(),
                approval.getRequesterUserName(),
                List.of(),
                List.of(),
                approval.getClientId(),
                approval.getClientName(),
                null
        );
        if (mcpAuthorizationService == null) {
            throw new org.springframework.security.access.AccessDeniedException("外部 MCP 权限服务尚未就绪");
        }
        var scope = mcpAuthorizationService.authorizeToolCall(requester, approval.getToolName(), frozenArguments, currentCatalog());
        long started = System.currentTimeMillis();
        frozenCallerOverride.set(requester);
        try {
            Object outcome = registry().call(approval.getToolName(), frozenArguments);
            if (revisionOf(outcome) != null) {
                recordExternalAudit(requester, approval.getToolName(), scope, "EXECUTED", approval.getRiskLevel(),
                        approval.getApprovalNo(), "SUCCEEDED", System.currentTimeMillis() - started, null, revisionOf(outcome));
            }
            Object payload = outcome instanceof McpIntakeAttachmentReader.Reply reply ? reply.fields() : outcome;
            return new McpApprovalService.FrozenToolResult(renderText(payload),
                    releasedOutputPaths(approval.getToolName(), payload, requester));
        } finally {
            frozenCallerOverride.remove();
        }
    }

    /**
     * accessEndpointSummary 在已配置时写入 loginUsername、loginPassword，据此收集可原样返回外部 AI 的字段路径。
     * 审批回查的执行结果是 JSON 字符串，路径要落到这段 JSON 内部。
     * 排查上下文（REQ-a365eca5）另外放行服务端核验的提交；其中的登录凭据只在调用方同时获授对应工具时放行。
     */
    private Set<String> releasedOutputPaths(String toolName, Object outcome, McpCallerContext caller) {
        if (JENKINS_JOB_TOOLS.contains(toolName)) {
            // Jenkins 的 fullName 是任务路径，会被列名规则当成人名掩成 c**，和同一对象里完好的 name 对不上。
            Set<String> released = new HashSet<>();
            collectTextFieldPaths(objectMapper.valueToTree(outcome), "fullName", "", released);
            return released;
        }
        if (McpCapabilityCatalog.isRepositoryRead(toolName) && revisionOf(outcome) != null) {
            // 只保留服务端核验的 SHA，防止数字片段被当成账号脱敏，文件正文仍按原规则处理。
            return Set.of("/revision/commitSha", "/revision/deploymentSha");
        }
        boolean approvalResult = McpCapabilityCatalog.APPROVAL_RESULT_TOOL.equals(toolName);
        boolean troubleshooting = McpCapabilityCatalog.TROUBLESHOOTING_CONTEXT_TOOL.equals(toolName);
        if (!approvalResult && !troubleshooting && !LOGIN_CREDENTIAL_TOOLS.contains(toolName)) {
            return Set.of();
        }
        Set<String> released = new HashSet<>();
        JsonNode root = objectMapper.valueToTree(outcome);
        String resultTool = toolName;
        String prefix = "";
        if (approvalResult) {
            if (!root.path("result").isTextual()) {
                return released;
            }
            prefix = "/result";
            resultTool = root.path("toolName").asText(null);
            try {
                root = objectMapper.readTree(root.path("result").asText());
            } catch (IOException ex) {
                return released;
            }
        }
        if (McpCapabilityCatalog.TROUBLESHOOTING_CONTEXT_TOOL.equals(resultTool)) {
            // REQ-a365eca5：提交是服务端核验的 SHA，同仓库读取一样原样返回，防止其中的数字串被当成账号脱敏。
            JsonNode items = root.path("repositories").path("items");
            for (int index = 0; index < items.size(); index++) {
                released.add(prefix + "/repositories/items/" + index + "/commitSha");
                released.add(prefix + "/repositories/items/" + index + "/deploymentSha");
            }
            if (grantedTool(caller, "get_requirement_test_context")) {
                addReleasedLoginCredentials(root.path("requirement").path("testContext").path("accessEndpoints"),
                        prefix + "/requirement/testContext/accessEndpoints", released);
            }
            // 登录凭据只在调用方同时获授 get_business_line_context 时原样返回，新工具不扩大凭据的可见范围。
            if (!grantedTool(caller, "get_business_line_context")) {
                return released;
            }
        }
        if (!LOGIN_CREDENTIAL_TOOLS.contains(resultTool) && !McpCapabilityCatalog.TROUBLESHOOTING_CONTEXT_TOOL.equals(resultTool)) {
            return released;
        }
        addReleasedLoginCredentials(root.path("accessEndpoints"), prefix + "/accessEndpoints", released);
        addReleasedLoginCredentials(root.path("testContext").path("accessEndpoints"), prefix + "/testContext/accessEndpoints", released);
        return released;
    }

    /** 结果里某个文本字段的全部 JSON 指针路径（数组带下标，键名按指针规则转义），供外部脱敏按路径放行。 */
    private static void collectTextFieldPaths(JsonNode node, String field, String path, Set<String> paths) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                String child = path + "/" + entry.getKey().replace("~", "~0").replace("/", "~1");
                if (field.equals(entry.getKey()) && entry.getValue().isTextual()) {
                    paths.add(child);
                }
                collectTextFieldPaths(entry.getValue(), field, child, paths);
            });
        } else if (node.isArray()) {
            for (int index = 0; index < node.size(); index++) {
                collectTextFieldPaths(node.get(index), field, path + "/" + index, paths);
            }
        }
    }

    /** 调用方是否获授某工具。内部调用不经过外部脱敏，按获授处理。 */
    private boolean grantedTool(McpCallerContext caller, String toolName) {
        return caller == null || !caller.isExternal()
                || mcpAuthorizationService != null && mcpAuthorizationService.isToolVisible(caller, toolName);
    }

    private void addReleasedLoginCredentials(JsonNode accessEndpoints, String path, Set<String> released) {
        for (int index = 0; index < accessEndpoints.size(); index++) {
            JsonNode endpoint = accessEndpoints.get(index);
            for (String field : List.of("loginUsername", "loginPassword")) {
                if (endpoint.hasNonNull(field)) {
                    released.add(path + "/" + index + "/" + field);
                }
            }
        }
    }

    private void validateRequiredArguments(String toolName, JsonNode arguments) {
        if (toolName == null) {
            return;
        }
        for (JsonNode tool : registry().listTools()) {
            if (!toolName.equals(tool.path("name").asText())) {
                continue;
            }
            JsonNode required = tool.path("inputSchema").path("required");
            if (required.isArray()) {
                for (JsonNode fieldNode : required) {
                    String field = fieldNode.asText();
                    if (field == null || field.isBlank()) {
                        continue;
                    }
                    if (arguments == null || !arguments.hasNonNull(field)
                            || (arguments.path(field).isTextual() && arguments.path(field).asText().isBlank())) {
                        throw new IllegalArgumentException("MCP 参数缺少字段：" + field);
                    }
                }
            }
            return;
        }
    }

    private McpCallerContext currentCaller() {
        McpCallerContext overridden = frozenCallerOverride.get();
        if (overridden != null) {
            return overridden;
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getDetails() instanceof McpCallerContext callerContext) {
            return callerContext;
        }
        return McpCallerContext.internalService();
    }

    private String resolveCurrentBaseUrl() {
        if (mcpGovernanceConfigService == null) {
            return "http://127.0.0.1:8080";
        }
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes servletAttrs) {
            return mcpGovernanceConfigService.resolveBaseUrl(servletAttrs.getRequest());
        }
        return mcpGovernanceConfigService.resolveBaseUrl(null);
    }

    private void recordExternalAudit(McpCallerContext caller,
                                     String toolName,
                                     McpAuthorizationService.AuthorizedScope scope,
                                     String decision,
                                     String riskLevel,
                                     String approvalNo,
                                     String status,
                                     long durationMillis,
                                     String error) {
        recordExternalAudit(caller, toolName, scope, decision, riskLevel, approvalNo, status, durationMillis, error, null);
    }

    private static McpRepositoryReader.Revision revisionOf(Object outcome) {
        return outcome instanceof Map<?, ?> map && map.get("revision") instanceof McpRepositoryReader.Revision revision
                ? revision : null;
    }

    private void recordExternalAudit(McpCallerContext caller, String toolName, McpAuthorizationService.AuthorizedScope scope,
                                     String decision, String riskLevel, String approvalNo, String status,
                                     long durationMillis, String error, McpRepositoryReader.Revision revision) {
        recordExternalAudit(caller, toolName, scope, decision, riskLevel, approvalNo, status, durationMillis, error, revision, null, 0);
    }

    /** 带分段耗时与结果体积的审计（REQ-a365eca5）；没有走完整调用链的调用方传 null。 */
    private void recordExternalAudit(McpCallerContext caller, String toolName, McpAuthorizationService.AuthorizedScope scope,
                                     String decision, String riskLevel, String approvalNo, String status,
                                     long durationMillis, String error, McpRepositoryReader.Revision revision,
                                     CallTiming timing, long resultBytes) {
        try {
            McpAuditLogger logger = this.gatewayAuditLogger;
            if (logger == null) {
                logger = McpAuditLogger.defaultLogger(objectMapper);
                this.gatewayAuditLogger = logger;
            }
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("tool", toolName == null ? "unknown" : toolName);
            fields.put("resourceType", scope == null ? "MCP" : scope.capabilityGroup());
            fields.put("targetKey", scope != null && scope.businessLineCode() != null ? scope.businessLineCode() : "-");
            fields.put("profileKey", scope != null && scope.environmentCode() != null ? scope.environmentCode() : "-");
            fields.put("callerType", caller.callerType().name());
            fields.put("userName", caller.userName());
            fields.put("clientId", caller.clientId());
            fields.put("clientName", caller.clientName());
            fields.put("clientTier", caller.clientTier().name());
            fields.put("decision", decision);
            fields.put("riskLevel", riskLevel);
            if (approvalNo != null) {
                fields.put("approvalNo", approvalNo);
            }
            fields.put("status", status);
            fields.put("durationMillis", durationMillis);
            if (timing != null) {
                fields.put("resultBytes", resultBytes);
                fields.put("authorizeMs", timing.authorizeMs());
                fields.put("riskMs", timing.riskMs());
                fields.put("executeMs", timing.executeMs());
                fields.put("renderMs", timing.renderMs());
            }
            if (revision != null) fields.put("revision", revision);
            if (error != null) {
                fields.put("error", error);
            }
            logger.record(fields);
        } catch (Exception ignored) {
            // 审计落盘失败不阻断工具响应
        }
    }

    /** 一次工具调用的分段耗时（REQ-a365eca5）：授权、风控、执行、渲染与脱敏；没走到的阶段为 0，量不到的为 -1。 */
    record CallTiming(long authorizeMs, long riskMs, long executeMs, long renderMs) {
    }

    /** 没走到的阶段没有时间点，沿用上一个已完成阶段的时间点，所以该段耗时为 0。 */
    static CallTiming callTiming(long startedAt, long authorizedAt, long riskDoneAt, long executedAt,
                                         long finishedAt, boolean executeUnknown) {
        long authorized = authorizedAt == 0 ? startedAt : authorizedAt;
        long riskDone = riskDoneAt == 0 ? authorized : riskDoneAt;
        long executed = executedAt == 0 ? riskDone : executedAt;
        return new CallTiming(authorized - startedAt, riskDone - authorized, executeUnknown ? -1 : executed - riskDone,
                executedAt == 0 ? 0 : finishedAt - executed);
    }

    private static long utf8Length(String text) {
        return text == null ? 0 : text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    private void logToolCall(String outcome, McpCallerContext caller, String name, JsonNode arguments, long duration,
                             long resultBytes, CallTiming timing) {
        log.info("MCP tool call {}. caller={}, tool={}, argsSize={}, durationMs={}, callerType={}, userId={}, turnKey={}, "
                        + "resultBytes={}, authorizeMs={}, riskMs={}, executeMs={}, renderMs={}",
                outcome, caller.userName(), name, arguments == null ? 0 : arguments.size(), duration,
                caller.callerType().name(), caller.userId(),
                cn.aslight.workhub.service.agent.AgentTurnKey.of(turnToken()), resultBytes,
                timing.authorizeMs(), timing.riskMs(), timing.executeMs(), timing.renderMs());
    }

    private record CachedRegistry(McpCatalogResponse source, McpResourceCatalog catalog, McpToolRegistry registry) {
    }

    private volatile CachedRegistry cachedRegistry;

    /** 注册表按资源目录实例缓存：目录没变就直接复用，变了才重建。包内可见供测试断言复用。 */
    McpToolRegistry registry() {
        return registrySnapshot().registry();
    }

    private McpResourceCatalog currentCatalog() {
        return registrySnapshot().catalog();
    }

    // 目录与注册表必须来自同一个请求快照。并发更新不能在两次读取间换掉刚校验的目标。
    private CachedRegistry registrySnapshot() {
        McpCatalogResponse source = mcpResourceService.catalog();
        CachedRegistry cached = cachedRegistry;
        if (cached != null && cached.source() == source) return cached;
        McpResourceCatalog catalog = objectMapper.convertValue(source, McpResourceCatalog.class);
        CachedRegistry snapshot = new CachedRegistry(source, catalog, buildRegistry(catalog));
        cachedRegistry = snapshot;
        return snapshot;
    }

    private McpToolRegistry buildRegistry(McpResourceCatalog catalog) {
        McpToolRegistry registry = McpToolRegistry.firstVersion(catalog, objectMapper);
        // 缓存工具注册表，不缓存可在线更新的生产分级标准。其他路径仍走原只读白名单。
        if (severityStandards != null) {
            registry.register("read_workhub_guide", "读取 AGENTS.md、研发规范，或传 patrol/severity-standard 读取通报策略中供巡检和自动判级共用的当前启用标准。",
                    objectSchema(List.of("path")), ToolAnnotations.readOnly(false), args -> {
                        String path = requireText(args, "path");
                        return PatrolSeverityStandardService.GUIDE_PATH.equals(path)
                                ? severityStandards.guide() : WorkhubGuides.read(path);
                    });
        }
        registry.register("list_mcp_targets", "List business lines, environments, database targets, server targets and, when registered, Kubernetes targets.",
                objectSchema(List.of()), ToolAnnotations.readOnly(false),
                args -> listTargetsForCurrentCaller(catalog));
        registry.register("get_business_line_context", "Get business line context. Set includeRepositories=true to discover authorized GitLab projectPaths for repository reads.",
                typedSchema().requiredText("businessLine").optionalBoolean("includeRepositories").build(), ToolAnnotations.readOnly(true),
                args -> businessLineContext(args, catalog));
        if (mcpApprovalService != null) {
            registry.register(McpCapabilityCatalog.APPROVAL_RESULT_TOOL,
                    "Query status and sanitized execution result of a pending MCP human secondary-approval request created for the current user.",
                    typedSchema().requiredText("approvalNo").build(),
                    ToolAnnotations.readOnly(false),
                    args -> mcpApprovalService.pollResultForAi(currentCaller(), requireText(args, "approvalNo"), resolveCurrentBaseUrl()));
        }
        if (troubleshootingContextService != null) {
            registry.register(McpCapabilityCatalog.TROUBLESHOOTING_CONTEXT_TOOL,
                    "Troubleshooting coordinates for one business line in one environment, in a single call: business line, "
                            + "GitLab and knowledge context, access endpoints, database and server targets, each repository's read "
                            + "branch and verified remote commit (a repository that cannot be resolved is marked with error, the others "
                            + "are still returned), the enabled log scopes with their log source (sourceType ELK or LTS), read targets and services, and the requirement context when "
                            + "intakeId is given. Start here instead of calling get_business_line_context, list_mcp_targets and "
                            + "get_requirement_test_context one by one. repositories.available is false when the caller may not read "
                            + "repository code, when the line has no readable repository, or when every repository failed for the same "
                            + "reason (then reason states it once and items only list projectPath; outside production pass intakeId or "
                            + "ask for the requirement instead of retrying each repository). commitSha is the remote branch head at checkedAt; compare it with deploymentSha or read "
                            + "matchesDeployment. environmentCode must be an enabled environment of the business line. logScopeNote explains when search_business_logs "
                            + "would refuse (several or no enabled log scopes). requirement is returned only for callers who may call get_requirement_test_context, "
                            + "and the requirement must belong to the requested business line.",
                    typedSchema().requiredText("businessLine").requiredText("environmentCode").optionalInteger("intakeId", 1, null).build(),
                    ToolAnnotations.readOnly(true),
                    args -> troubleshootingContext(args, catalog));
        }
        registerSchemaTool(registry, catalog);
        registerIntakeTools(registry, catalog);
        registerGitlabTools(registry);
        registerBusinessLogTools(registry, catalog);
        registerKubernetesTools(registry, catalog);
        registerRepositoryFileTools(registry);
        if (platformDocuments != null) {
            registry.register("list_workhub_documents", "列出已入库的工作台文档。prefix 相对于工作台目录，分页返回文档路径。",
                    typedSchema().optionalText("prefix").optionalInteger("offset", 0, null).optionalInteger("limit", 1, 500).build(),
                    ToolAnnotations.readOnly(false),
                    args -> platformDocuments.listPlatformDocuments(optionalText(args, "prefix"),
                            optionalInt(args, "offset", 0, 0, Integer.MAX_VALUE), optionalInt(args, "limit", 100, 1, 500)));
            registry.register("read_workhub_document", "按列表中的相对路径读取入库文档，缓存缺失时恢复。二进制及分段读取返回 base64。",
                    typedSchema().requiredText("path").optionalInteger("offset", 0, null).optionalInteger("maxBytes", 1, 262144).build(),
                    ToolAnnotations.readOnly(false),
                    args -> platformDocuments.readPlatformDocument(requireText(args, "path"),
                            optionalInt(args, "offset", 0, 0, Integer.MAX_VALUE), optionalInt(args, "maxBytes", 65536, 1, 262144)));
        }
        registerIntegrationQueryTools(registry);
        registerWecomRobotTools(registry);
        registerMemoryTools(registry);
        registerAgentChatBridgeTools(registry);
        registerCollaborationTools(registry);
        registerImTurnTools(registry);
        registerAgentOrganizationTools(registry);
        registerA2aDelegationTools(registry);
        registerDeliverableTools(registry);
        registerRepositoryBlameTools(registry);
        return registry;
    }

    private void registerCollaborationTools(McpToolRegistry registry) {
        var tools = collaboration == null ? null : collaboration.getIfAvailable();
        if (tools == null || !tools.enabled()) return;
        CollaborationTools.PERMISSION.forEach((name, action) -> registry.register(name,
                "受控协作工具，id 为目标，command 为协作契约 JSON 字符串。权限 " + action,
                objectSchema(List.of(), "id", "command"),
                CollaborationTools.writes(name) ? ToolAnnotations.additive(true, false) : ToolAnnotations.readOnly(false),
                args -> {
                    if (currentCaller().isExternal()) throw new AccessDeniedException("仅限内部协作轮次");
                    return tools.call(turnToken(), name, args);
                }));
    }

    /**
     * REQ-f28567e3：notify_agent_owner——会话里 @ 数字分身的人问到要归属人本人拿主意的事，把问题转达给归属人（站内信）。
     * 只认本轮令牌，由通知服务核对是平台任务的轮次；未装配时 tools/list 不出现。
     */
    private void registerImTurnTools(McpToolRegistry registry) {
        if (imOwnerNotifier == null) return;
        registry.register(ImTurnToolPolicy.NOTIFY_OWNER_TOOL,
                "Forward ONE question to the owner of this digital employee, ONLY when the question needs the owner's own decision "
                        + "(a commitment, a schedule, a ruling or an approval) and you must not answer on the owner's behalf. "
                        + "question is what was asked, in one or two sentences; reason is why it needs the owner personally; "
                        + "groupName is optional. The owner gets one WorkHub notification per platform task: later calls in the same task "
                        + "do not send another. After calling it, tell the asker the matter needs the owner's confirmation.",
                typedSchema().requiredText("question").requiredText("reason").optionalText("groupName").build(),
                ToolAnnotations.additive(true, false),
                args -> {
                    // 与协作工具同例：外部身份不得凭 turn 调用；是否是平台任务轮次由通知服务按令牌核对。
                    if (currentCaller().isExternal()) throw new AccessDeniedException("notify_agent_owner 仅限数字员工的平台任务轮次");
                    return imOwnerNotifier.notifyForChatTurn(turnToken(), requireText(args, "question"),
                            optionalText(args, "groupName"), requireText(args, "reason"));
                });
    }

    /**
     * REQ-2f35ccc2：数字员工组织关系工具。都只认本轮令牌（不回落到唯一进行中的轮次），登记为内部专用，
     * 外部调用者与受控协作轮次都到不了这里。派发与汇报会在对方的员工上新开一轮运行，不幂等。
     */
    private void registerAgentOrganizationTools(McpToolRegistry registry) {
        if (agentOrganizationService != null) {
            registry.register("get_agent_organization",
                    "读取当前数字员工的组织关系（管理员设定的直接上级与直接下属）。组织关系只说明责任分工，不扩大授权范围。"
                            + "只能在数字员工的对话轮次中调用。",
                    typedSchema().build(), ToolAnnotations.readOnly(true),
                    args -> agentOrganizationService.readForChatTurn());
            registry.register("list_subordinate_reports",
                    "读取直接下属最近已结束轮次的正式巡检报告。返回投影：报告头、检查项、问题、行动与证据引用，不含证据的原始结果与定位。"
                            + "关系限定业务线时只返回执行范围完全落在该业务线内的报告。subordinateAgentId 省略时对每个直接下属各取最近几份。",
                    typedSchema().optionalText("subordinateAgentId").optionalInteger("limit", 1, 10).build(),
                    ToolAnnotations.readOnly(true),
                    args -> agentOrganizationService.reportsForChatTurn(optionalText(args, "subordinateAgentId"),
                            optionalInt(args, "limit", 3, 1, 10)));
        }
        if (agentOrgTasks != null) {
            registry.register("assign_subordinate_task",
                    "给当前数字员工的一名直接下属派发任务：平台在下属的新会话（来源「上级派发」）里排一轮运行，"
                            + "范围限定为所指的一个业务线与环境，须在下属的授权范围内且在组织关系覆盖的业务线内。"
                            + "task 写清要做什么与验收要求；dueMinutes 是截止分钟数；reportBack 缺省为真，任务结束后结果会作为汇报回到你的会话。"
                            + "汇报会话内不能调用。",
                    typedSchema().requiredText("subordinateAgentId").requiredText("businessLineCode").requiredText("environmentCode")
                            .requiredText("task").optionalText("title").optionalInteger("dueMinutes", 5, 1440).optionalBoolean("reportBack").build(),
                    ToolAnnotations.additive(false, false),
                    args -> agentOrgTasks.assignForChatTurn(requireText(args, "subordinateAgentId"),
                            requireText(args, "businessLineCode"), requireText(args, "environmentCode"), requireText(args, "task"),
                            optionalText(args, "title"), args.hasNonNull("dueMinutes") ? optionalInt(args, "dueMinutes", 30, 5, 1440) : null,
                            optionalBooleanValue(args, "reportBack")));
            registry.register("report_to_superior",
                    "向当前数字员工的一名直接上级汇报：平台在上级的新会话（来源「下属汇报」）里排一轮运行，上级会在其中读到内容。"
                            + "限定业务线的上级只接受本轮范围全部落在该业务线内的汇报。汇报会话内不能调用。",
                    typedSchema().requiredText("superiorAgentId").requiredText("content").optionalText("title").build(),
                    ToolAnnotations.additive(false, false),
                    args -> agentOrgTasks.reportForChatTurn(requireText(args, "superiorAgentId"), requireText(args, "content"),
                            optionalText(args, "title")));
            registry.register("list_org_tasks",
                    "列出当前数字员工发出与收到的组织任务（派发与汇报），含方向、对方、状态、是否逾期与结果摘要。"
                            + "status 可选 OPEN、SUCCEEDED、FAILED、CANCELLED。",
                    typedSchema().optionalText("status").optionalInteger("limit", 1, 50).build(),
                    ToolAnnotations.readOnly(true),
                    args -> agentOrgTasks.listForChatTurn(optionalText(args, "status"), args.hasNonNull("limit") ? optionalInt(args, "limit", 10, 1, 50) : null));
        }
    }

    /**
     * REQ-79894896：数字员工发起 A2A 委派的五个工具。都只认本轮令牌，不接受指定员工或操作者的参数；登记为内部专用，
     * 外部调用者与受控协作轮次都到不了这里。委派开关关闭时不登记。内容会离开 WorkHub，文本在服务端脱敏后才发送。
     */
    private void registerA2aDelegationTools(McpToolRegistry registry) {
        if (a2aDelegations == null || a2aProperties == null || collaborationSwitches == null
                || !a2aProperties.a2aDelegationOpen(collaborationSwitches)) return;
        registry.register(A2aTools.DELEGATE,
                "把一项任务交给管理员已授权的外部对端（A2A）：peer 是对端别名；text 是自然语言任务，或用 skill 加 input 发结构化任务，二者选一。"
                        + "文本发送前会脱敏；只能发往授权给当前员工的对端、模式与技能，本轮最多 5 个、同时未结束 3 个。"
                        + "只能在普通对话轮次或未纳管的定时轮次里调用；A2A 回报会话和其他系统来源的会话里不能调用。员工与操作者由当前轮次确定。"
                        + "结果会作为回报回到你的会话。",
                objectArgument("input", typedSchema().requiredText("peer").optionalText("text").optionalText("skill")),
                ToolAnnotations.additive(false, false), args -> a2aDelegations.delegate(a2aArguments(args)));
        registry.register(A2aTools.LIST,
                "列出当前数字员工发起的 A2A 委派（状态、对端、结果摘要），最近创建的在前。status 可选：SENDING、SENT、INPUT_REQUIRED、COMPLETED、"
                        + "FAILED、REJECTED、CANCELED、UNKNOWN、MANUAL；limit 缺省 10，最大 50。只能看本员工发起的。",
                typedSchema().optionalText("status").optionalInteger("limit", 1, 50).build(),
                ToolAnnotations.readOnly(true), args -> a2aDelegations.list(a2aArguments(args)));
        registry.register(A2aTools.GET,
                "读取当前数字员工发起的一条 A2A 委派：状态与脱敏后的结果或原因。taskId 是委派任务号。只能看本员工发起的。",
                typedSchema().requiredText("taskId").build(), ToolAnnotations.readOnly(true),
                args -> a2aDelegations.get(a2aArguments(args)));
        registry.register(A2aTools.SUPPLY,
                "对端要求补充输入（委派状态为 INPUT_REQUIRED）时，向该 A2A 委派补交输入：taskId 加 text，或 taskId 加 input，二者选一。"
                        + "补交的文本同样脱敏。补交后继续跟踪，结束时结果会作为回报回到你的会话。",
                objectArgument("input", typedSchema().requiredText("taskId").optionalText("text")),
                ToolAnnotations.additive(false, false), args -> a2aDelegations.supply(a2aArguments(args)));
        registry.register(A2aTools.CANCEL,
                "取消当前数字员工发起、尚未结束的 A2A 委派：向对端发出取消请求。taskId 是委派任务号。",
                typedSchema().requiredText("taskId").build(), ToolAnnotations.destructive(false, false),
                args -> a2aDelegations.cancel(a2aArguments(args)));
    }

    /** input 是任意 JSON 对象：在入参约定里按真实类型声明为 object，其余参数沿用 typedSchema。 */
    private ObjectNode objectArgument(String name, McpInputSchema schema) {
        ObjectNode node = schema.build();
        ((ObjectNode) node.get("properties")).set(name, objectMapper.createObjectNode().put("type", "object"));
        return node;
    }

    /** A2A 委派服务自己解析并校验参数（含拒绝清单外的参数），这里原样转交。 */
    private static String a2aArguments(JsonNode args) { return args == null ? "{}" : args.toString(); }

    /** 含数值、布尔或枚举参数的工具用它按真实类型声明入参；其余工具仍用 objectSchema。 */
    private McpInputSchema typedSchema() {
        return McpInputSchema.of(objectMapper);
    }

    /**
     * REQ-5e0a9e11 T-13、REQ-c051a911：对话内企业能力——定时、正式报告、业务监测、代码交付与工单。
     * 都只作用于“本轮工具令牌定位到的轮次”所属的员工；定时只能经 update_schedule 写平台调度配置，
     * 模型不得经 Shell 写服务器 crontab/schtasks。按工具所在服务逐个装配，未装配的工具不出现。
     */
    private void registerAgentChatBridgeTools(McpToolRegistry registry) {
        if (agentChatBridgeService != null) {
            registry.register("update_schedule",
                    "Adjust the schedule of the current digital employee. Provide cron (six-field Spring expression like '0 0 9 * * *') "
                            + "to enable scheduled runs; enabled=false restores manual mode and stops scheduling; "
                            + "instruction is what the employee must do on each scheduled run (plain text, overwrites the previous instruction). "
                            + "Omitting both cron and enabled keeps the current schedule and only updates the instruction. "
                            + "Scheduling MUST only go through this tool; never write server crontab/schtasks or any OS-level timers via Shell. "
                            + "Only usable inside a running conversation turn of the employee's owner or an agent manager.",
                    typedSchema().optionalText("cron").optionalBoolean("enabled").optionalText("instruction").build(),
                    ToolAnnotations.destructive(true, false),
                    args -> agentChatBridgeService.updateScheduleForChatTurn(
                            optionalText(args, "cron"),
                            optionalText(args, "enabled"),
                            optionalText(args, "instruction")));
            registry.register("create_issue",
                    "Create one ticket under Demands -> Ticket Center (需求管理 -> 工单中心) ONLY when the user explicitly asks to create a ticket for a finding or problem. "
                            + "Pass title, severity (P0/P1/P2/P3), and structured context (problemSummary or description, evidenceSummary, rootCause, fixSuggestion, optional businessLineCode/environmentCode/systemName/repoName/branchName/signature). "
                            + "工单用简明中文。现象用一两句话说明时间、影响和关键数字，根因区分已证实原因与待核实推测。"
                            + "建议按处理顺序、关键证据按支持结论的事实，各列 1 至 3 条，分条换行，不重复或编造。"
                            + "标题和正文不写工具名、环境代号、数据库或库表字段名、查询语句、地址及原始日志。"
                            + "业务线和环境仍按授权范围填入专用字段。 "
                            + "The platform automatically attaches the current employee, conversation, turn and report, deduplicates active tickets by (businessLineCode, signature), and returns ticketNo plus pagePath.",
                    typedSchema().requiredText("title").requiredEnum("severity", "P0", "P1", "P2", "P3")
                            .optionalText("problemSummary").optionalText("description")
                            .optionalText("evidenceSummary").optionalText("rootCause").optionalText("fixSuggestion")
                            .optionalText("businessLineCode").optionalText("environmentCode").optionalText("systemName")
                            .optionalText("repoName").optionalText("branchName").optionalText("signature").build(),
                    ToolAnnotations.additive(true, false),
                    args -> {
                        String summary = optionalText(args, "problemSummary");
                        if (summary == null || summary.isBlank()) summary = optionalText(args, "description");
                        return agentChatBridgeService.createIssueForChatTurn(
                                requireText(args, "title"),
                                requireText(args, "severity"),
                                summary,
                                optionalText(args, "evidenceSummary"),
                                optionalText(args, "rootCause"),
                                optionalText(args, "fixSuggestion"),
                                optionalText(args, "businessLineCode"),
                                optionalText(args, "environmentCode"),
                                optionalText(args, "systemName"),
                                optionalText(args, "repoName"),
                                optionalText(args, "branchName"),
                                optionalText(args, "signature"));
                    });
            registry.register("list_issues",
                    "List iteration tickets associated with the current digital employee, conversation or business line (read-only, up to 50). Optional scope: agent | conversation | business_line.",
                    typedSchema().optionalText("scope").optionalText("status").build(),
                    ToolAnnotations.readOnly(false),
                    args -> agentChatBridgeService.listIssuesForChatTurn(
                            optionalText(args, "scope"),
                            optionalText(args, "status")));
        }
        if (chatProgress != null) {
            registry.register(CHAT_PROGRESS,
                    "普通会话使用其他工具前先单独报告下一步，用户追加要求时简述调整。updateId 为本轮唯一编号，text 不超过 300 字，禁止内部推理和敏感信息。被过滤时无需重试。",
                    objectSchema(List.of("updateId","text")), ToolAnnotations.additive(true,false),
                    args -> Map.of("accepted",chatProgress.report(turnToken(), currentCaller().clientId(),
                            requireText(args,"updateId"), requireText(args,"text"))));
        }
        if (agentReportToolService != null) {
            registry.register("submit_report",
                    "Submit the formal report of this conversation turn. Write the report JSON first (structure and field writing guidelines: "
                            + ".workhub/report-schema.json in the employee workspace; follow each field's description for concise, human-readable reporting; "
                            + "bare reports use v2. For explicitly enabled patrols, use .workhub/report-v3.schema.json "
                            + "with schemaVersion 3 and risk facts linked to evidence from that finding), "
                            + "then pass its path. path must stay inside the employee workspace (normalized, no symbolic links or directories). "
                            + "One report per turn: resubmitting identical content is accepted, different content is rejected. "
                            + "Suggested priorities never grant permissions. WorkHub checks evidence, scope and policy per finding. "
                            + "P3 improvements are scheduled separately. Supply introducer only when known.",
                    objectSchema(List.of("path")), ToolAnnotations.additive(true, false),
                    args -> agentReportToolService.submitForChatTurn(requireText(args, "path")));
        }
        if (agentTestCaseResultToolService != null) {
            // REQ-e28a2785：入参是一组结果，每个元素是用例编号、结果、理由和可选的截图路径
            ObjectNode schema = typedSchema().build();
            ObjectNode list = schema.putObject("properties").putObject("results");
            list.put("type", "array");
            list.put("minItems", 1);
            ObjectNode entry = list.putObject("items");
            entry.put("type", "object");
            ObjectNode fields = entry.putObject("properties");
            fields.putObject("caseId").put("type", "integer");
            ObjectNode result = fields.putObject("result");
            result.put("type", "string");
            ArrayNode outcomes = result.putArray("enum");
            for (String value : List.of("PASS", "FAIL", "SKIPPED", "ERROR")) outcomes.add(value);
            fields.putObject("reason").put("type", "string");
            fields.putObject("evidencePath").put("type", "string");
            entry.putArray("required").add("caseId").add("result");
            schema.putArray("required").add("results");
            registry.register("report_test_case_results",
                    "Report the execution results of the test cases given to you in this automated test round. "
                            + "Call it once with every case: results is an array of {caseId (the integer id listed in the task), "
                            + "result (PASS | FAIL | SKIPPED | ERROR), reason, evidencePath}. "
                            + "reason is required for FAIL, SKIPPED and ERROR and must say what actually happened. "
                            + "Use ERROR when you could not execute the case (no suitable tool, missing test data, environment unreachable, "
                            + "needs a human decision); it is not counted as a failure. Never report a result you did not actually verify. "
                            + "evidencePath is an optional screenshot path inside the employee workspace. "
                            + "Each case can be reported only once in this round.",
                    schema, ToolAnnotations.additive(true, false),
                    args -> agentTestCaseResultToolService.reportForChatTurn(args.path("results").toString()));
        }
        if (agentMonitorToolService != null) {
            registry.register("run_business_monitor",
                    "Submit one formal business monitoring batch (configId from the workspace guide's scenario list) and wait for its result "
                            + "(up to 120 seconds per call). Idempotent per turn and scenario: calling again returns the same batch. "
                            + "checkDate is optional (defaults to the scenario default). Report strictly from the returned rule results: "
                            + "FAILED, not-executed or no-sample results must never be reported as normal.",
                    typedSchema().requiredInteger("configId", 1, Integer.MAX_VALUE).optionalText("checkDate").build(),
                    ToolAnnotations.additive(true, false),
                    args -> {
                        String checkDate = optionalText(args, "checkDate");
                        return agentMonitorToolService.runForChatTurn(
                                requireLong(args, "configId"),
                                checkDate == null ? null : java.time.LocalDate.parse(checkDate));
                    });
        }
        if (agentDeliveryService != null) {
            registry.register("submit_delivery",
                    "Declare the delivery of ONE repository of this conversation turn. The platform reads GitLab back: the declaration is verified "
                            + "only when the head commit of the remote branch equals the declared commit (full 40-character SHA). "
                            + "projectPath is the GitLab project path (group/project) inside an authorized business line group; "
                            + "mrUrl is the merge request address when there is one. A verified repository cannot be declared twice in the same turn; "
                            + "an unverified one can be declared again after pushing.",
                    objectSchema(List.of("projectPath", "branch", "commit"), "mrUrl"), ToolAnnotations.additive(true, false),
                    args -> agentDeliveryService.submitForChatTurn(
                            requireText(args, "projectPath"),
                            requireText(args, "branch"),
                            requireText(args, "commit"),
                            optionalText(args, "mrUrl")));
        }
    }

    /** REQ-2c66af44 v2.2：仓库提交归属（只读，仅数字员工内部）——巡检时查文件各段代码的提交与作者，用来定位问题引入人。 */
    private void registerRepositoryBlameTools(McpToolRegistry registry) {
        if (repositoryBlameService == null) {
            return;
        }
        registry.register("repository_blame",
                "Read-only git blame of ONE file in a business-line GitLab repository: who last changed each block of lines, "
                        + "with commit, commit time and author, to find out who introduced a problem. "
                        + "repository is the repository name or path inside the business line group; ref defaults to the default branch. "
                        + "Whole-file blame is limited to 5000 lines; pass lineStart/lineEnd (at most 500 lines) for large files or to get per-range commits. "
                        + "Results are aggregated server-side and no file content is returned; matchedUsers lists WorkHub accounts resolved from the authors.",
                typedSchema().requiredText("businessLineCode").requiredText("repository").requiredText("file")
                        .optionalInteger("lineStart", 1, null).optionalInteger("lineEnd", 1, null).optionalText("ref").build(),
                ToolAnnotations.readOnly(true),
                args -> {
                    // 查询服务返回的是 Jackson 3 节点，本类按 Jackson 2 序列化：在边界上转成 JSON 文本，否则会被当成普通对象输出一堆属性
                    return repositoryBlameService.blame(
                                    requireText(args, "businessLineCode"),
                                    requireText(args, "repository"),
                                    requireText(args, "file"),
                                    optionalPositiveInt(args, "lineStart"),
                                    optionalPositiveInt(args, "lineEnd"),
                                    optionalText(args, "ref"))
                            .toPrettyString();
                });
    }

    /** REQ-5e0a9e11 T-15：交付物通道工具——只收当前员工工位目录内的普通文件（拒绝越界、符号链接与目录）。 */
    private void registerDeliverableTools(McpToolRegistry registry) {
        if (agentDeliverableService == null) {
            return;
        }
        registry.register("submit_deliverable",
                "Submit one file generated in the current digital employee's workspace as a deliverable attached to this conversation turn. "
                        + "path must stay inside the employee workspace (normalized, no symbolic links or directories); allowed extensions: "
                        + "html/htm/md/txt/csv/json/xlsx/png/jpg/jpeg; one file at most 10 MB and at most 10 files per turn. "
                        + "The file content is stored with SHA-256 and delivered to the user as an attachment card after the turn finishes.",
                objectSchema(List.of("path"), "filename", "description"), ToolAnnotations.additive(false, false),
                args -> agentDeliverableService.submitForChatRun(
                        requireText(args, "path"),
                        optionalText(args, "filename"),
                        optionalText(args, "description")));
    }

    private static void validateMemoryArguments(JsonNode args, Set<String> allowed) {
        if (args == null || !args.isObject()) throw new IllegalArgumentException("INVALID_ENTRY 需要对象参数");
        var keys = args.fieldNames();
        while (keys.hasNext()) {
            String field = keys.next();
            if (!allowed.contains(field) || !args.path(field).isTextual()) {
                throw new IllegalArgumentException("INVALID_ENTRY 记忆操作只允许声明的字符串字段");
            }
        }
    }

    /** 作用域由本轮令牌确定。MCP 只返回暂存回执，成功收尾才发布新版本。 */
    private void registerMemoryTools(McpToolRegistry registry) {
        if (agentMemoryService == null) {
            return;
        }
        registry.register("memory_save",
                "Stage a named memory change for this authorized turn only. STAGED is pending until the turn commits. Never claim a staged write is saved. "
                        + "name must match [A-Za-z0-9_-]+; description is a one-line summary shown in the memory index; "
                        + "type categorizes the entry (e.g. reference, preference, fact); content is the markdown body, UTF-8 bytes must be 1-262144.",
                objectSchema(List.of("name", "content"), "description", "type").put("additionalProperties", false),
                ToolAnnotations.destructive(true, false),
                args -> {
                    validateMemoryArguments(args, Set.of("name", "content", "description", "type"));
                    requireText(args, "content");
                    return agentMemoryService.saveForChatRun(requireText(args, "name"), optionalText(args, "description"),
                            optionalText(args, "type"), args.path("content").asText());
                });
        registry.register("memory_delete",
                "Stage deletion in the current authorized memory scope. STAGED is pending until the turn commits. Only names matching [A-Za-z0-9_-]+ are accepted.",
                objectSchema(List.of("name")).put("additionalProperties", false), ToolAnnotations.destructive(true, false),
                args -> {
                    validateMemoryArguments(args, Set.of("name"));
                    return agentMemoryService.deleteForChatRun(requireText(args, "name"));
                });
    }

    private Object repositoryCall(JsonNode args, McpRepositoryReader.Read operation) {
        try {
            if (!currentCaller().isExternal()) return operation.apply(repositoryFileService);
            if (repositoryReader == null || mcpExternalOutputMasker == null) {
                throw new IllegalStateException("仓库核验或脱敏服务尚未就绪");
            }
            return repositoryReader.read(currentCatalog(), args, operation);
        } catch (IOException | java.nio.file.InvalidPathException ex) {
            throw new IllegalArgumentException("仓库文件访问失败，请核对仓库相对路径与文件类型。", ex);
        } catch (org.springframework.dao.DataAccessException ex) {
            throw new IllegalStateException("REMOTE_UNAVAILABLE 无法核实仓库上下文，请稍后重试。", ex);
        }
    }

    private McpInputSchema repositorySchema() {
        // 内部任务仍使用其绑定的分析目录。外部业务仓库参数在执行前强制校验。
        return typedSchema().requiredText("path").optionalText("businessLineCode")
                .optionalText("environmentCode").optionalText("projectPath").optionalInteger("intakeId", 1, null)
                .optionalText("bindingId").optionalText("expectedSha");
    }

    private Integer repositoryLimit(JsonNode args, String name, int max) {
        return args.hasNonNull(name) ? optionalInt(args, name, 0, 0, max) : null;
    }

    private void registerRepositoryFileTools(McpToolRegistry registry) {
        if (repositoryFileService == null || !repositoryFileService.enabled()) return;
        String guidance = " 员工查代码必传 businessLineCode、environmentCode、projectPath 和相对 path（根目录用 .）。"
                + "指定需求传 intakeId，多部署目标传 bindingId。用 get_business_line_context 的 includeRepositories=true 查仓库。"
                + "每次核对 GitLab 最新提交，连续读取回传 revision.commitSha 作为 expectedSha，版本变化时重新读取。"
                + "内部任务仍使用绑定目录。不得自行扩大路径白名单。";
        registry.register("list_repository_files", "列出受管仓库目录。" + guidance,
                repositorySchema().optionalInteger("maxDepth", 0, 12).optionalInteger("maxEntries", 0, 2000).build(),
                ToolAnnotations.readOnly(true),
                args -> repositoryCall(args, files -> files.list(requireText(args, "path"),
                        repositoryLimit(args, "maxDepth", 12), repositoryLimit(args, "maxEntries", 2000))));
        registry.register("read_repository_text_file", "读取仓库 UTF-8 文本文件。" + guidance,
                repositorySchema().optionalInteger("maxBytes", 0, 1048576).build(),
                ToolAnnotations.readOnly(true),
                args -> repositoryCall(args, files -> files.readTextFile(requireText(args, "path"),
                        repositoryLimit(args, "maxBytes", 1048576))));
        registry.register("search_repository_text", "按固定关键词检索仓库文本。" + guidance,
                repositorySchema().requiredText("keyword").optionalInteger("maxMatches", 0, 100).build(),
                ToolAnnotations.readOnly(true),
                args -> repositoryCall(args, files -> files.searchText(requireText(args, "path"), requireText(args, "keyword"),
                        repositoryLimit(args, "maxMatches", 100))));
    }

    private void registerBusinessLogTools(McpToolRegistry registry, McpResourceCatalog catalog) {
        if (businessLogSearchService == null) {
            return;
        }
        registry.register("search_business_logs", "Preferred production log query. Search the controlled live log scope for one business line and environment; the scope's log source is ELK or Huawei Cloud LTS and the response's sourceType says which (indexPatterns lists the scope's read targets: index patterns for ELK, log group/log stream ids for LTS). serviceNames and levels are comma-separated; no raw index or DSL is accepted. "
                        + "Without view it returns raw lines newest first. Add view=clustered to get counts in one call instead: totalHits, exact counts per service and level, and up to 30 message clusters "
                        + "sorted by count, each with count, first/last time, up to two samples and traceIds. Always check view (must be clustered), countKind (EXACT = the sample covers every hit, so cluster counts are real totals; "
                        + "SAMPLE = cluster counts are only within the returned sample, see coverage) and note (why a total is missing). On an LTS scope the total is exact only when the scope lists its services and the request needs at most 64 cells (service x level x stream); otherwise note says so. errorType filters by exception type and sampleLimit (1-1000, default 300) "
                        + "sizes the clustered sample; both are rejected unless view=clustered. The clustered view has no query receipt: keep the raw view where a receipt is required.",
                typedSchema().requiredText("businessLine").requiredText("environmentCode")
                        .optionalText("serviceNames").optionalText("levels").optionalText("from").optionalText("to")
                        .optionalText("phrase").optionalText("traceId").optionalText("requestId")
                        .optionalInteger("limit", 1, 100)
                        .optionalText("view").optionalText("errorType").optionalInteger("sampleLimit", 1, 1000).build(),
                ToolAnnotations.readOnly(true),
                args -> searchBusinessLogs(args, catalog));
    }

    private Object searchBusinessLogs(JsonNode args, McpResourceCatalog catalog) {
        String businessLine = requireText(args, "businessLine");
        McpResourceCatalog.BusinessLine matched = findBusinessLine(catalog, businessLine);
        if (matched == null) {
            throw new IllegalArgumentException("业务线不存在：" + businessLine);
        }
        // 聚类视图专用的两个参数未传时必须留空：服务层不允许原始视图带它们。
        BusinessLogSearchRequest request = new BusinessLogSearchRequest(
                matched.code(),
                requireText(args, "environmentCode"),
                optionalCsv(args, "serviceNames"),
                optionalCsv(args, "levels"),
                optionalText(args, "from"),
                optionalText(args, "to"),
                optionalText(args, "phrase"),
                optionalText(args, "traceId"),
                optionalText(args, "requestId"),
                optionalInt(args, "limit", 50, 1, 100),
                optionalText(args, "view"),
                optionalText(args, "errorType"),
                args.hasNonNull("sampleLimit") ? optionalInt(args, "sampleLimit", 300, 1, 1000) : null
        );
        return "clustered".equalsIgnoreCase(request.view())
                ? businessLogSearchService.searchClustered(request)
                : businessLogSearchService.search(request);
    }

    /** 数字员工唯一的企微出口：webhook 服务端配置，AI 只提供 markdown 内容。 */
    private void registerWecomRobotTools(McpToolRegistry registry) {
        if (wecomRobotMessageSender == null) {
            return;
        }
        registry.register("send_wecom_robot_markdown",
                "Send one markdown message to the configured WeCom group robot (system config wecom.agent.webhook, server-side only). "
                        + "content is the markdown body, UTF-8 bytes must be 1-4096; use for digital-employee patrol summaries, at most one summary per run.",
                objectSchema(List.of("content")), ToolAnnotations.destructive(false, true),
                args -> wecomRobotMessageSender.send(requireText(args, "content")));
    }

    private void registerIntakeTools(McpToolRegistry registry, McpResourceCatalog catalog) {
        registry.register("get_intake_detail",
                "Read one requirement-management intake detail by intakeId, or by approvalCode (exactly one of them). "
                        + "When approvalCode matches no intake and is a WeCom approval number, returns that approval from the "
                        + "synced WeCom approval records instead, marked source=WECOM_APPROVAL: the summary plus, once the "
                        + "content has been synced (contentStatus=SYNCED), department, form fields, approval opinions, process "
                        + "comments and attachments. Read a synced attachment by its attachmentId with get_intake_attachment "
                        + "or download_intake_attachment, passing the same approvalCode.",
                typedSchema().optionalInteger("intakeId", 1, null).optionalText("approvalCode").build(),
                ToolAnnotations.readOnly(false), this::intakeDetail);
        if (attachmentReader != null) {
            registry.register(McpCapabilityCatalog.INTAKE_ATTACHMENT_TOOL,
                    "读取需求附件完整可提取正文。ZIP 默认列目录，传 entryIndex 读取成员。可按 Unicode 码点或目录项用 offset、limit 分页，"
                            + "续读时以 nextOffset 作为 offset，以 fileSha256 作为 expectedFileSha256。图片返回说明，原件使用 download_intake_attachment。"
                            + "未录入需求清单的企微审批附件（附件 ID 来自 get_intake_detail 等工具的同步记录）传 approvalCode 读取。",
                    typedSchema().requiredInteger("attachmentId", 1, null).optionalInteger("intakeId", 1, null)
                            .optionalText("approvalCode")
                            .optionalInteger("entryIndex", 0, null).optionalInteger("offset", 0, null)
                            .optionalInteger("limit", 1, null).optionalText("expectedFileSha256").build(),
                    ToolAnnotations.readOnly(false), args -> readIntakeAttachment(args, false));
            registry.register(McpCapabilityCatalog.INTAKE_ATTACHMENT_DOWNLOAD_TOOL,
                    "独立授权获取需求附件原件，包括截图、ZIP 整包或指定 entryIndex 的成员。按字节读取，每块最多 65536 字节。"
                            + "逐块解码 Base64 content，以 nextOffset 作为 offset，以 fileSha256 作为 expectedFileSha256，读至 complete=true，拼接后校验 sha256。"
                            + "归属必须明确：需求附件传 intakeId，未录入需求清单的企微审批附件传 approvalCode，两者必须且只能填一个。",
                    typedSchema().requiredInteger("attachmentId", 1, null).optionalInteger("intakeId", 1, null)
                            .optionalText("approvalCode")
                            .optionalInteger("entryIndex", 0, null).optionalInteger("offset", 0, null)
                            .optionalInteger("limit", 1, McpIntakeAttachmentReader.CHUNK_BYTES)
                            .optionalText("expectedFileSha256").exactlyOneOf("intakeId", "approvalCode").build(),
                    ToolAnnotations.readOnly(false), args -> readIntakeAttachment(args, true));
        }
        registry.register("search_intakes",
                "Search requirement-management intakes by approvalCode, requirementName and/or keyword. keyword is a case-insensitive "
                        + "substring match across approval code, requirement name/digest/summary, remark, proposer and development owner "
                        + "(account or display name). "
                        + "When nothing matches and approvalCode is a WeCom approval number, returns that approval from "
                        + "the synced WeCom approval records instead (summary, plus form content and attachments when synced), "
                        + "marked source=WECOM_APPROVAL.",
                typedSchema().optionalText("approvalCode").optionalText("requirementName").optionalText("keyword")
                        .optionalInteger("limit", 1, 50).build(),
                ToolAnnotations.readOnly(false),
                this::searchIntakes);
        registry.register("get_requirement_test_context",
                "Resolve a requirement by intakeId, approvalCode, requirementName or keyword (name/digest/summary/remark/proposer/development owner), "
                        + "then return business-line, branch, "
                        + "access endpoints, SERVER/DB and GitLab/knowledge context for testing. "
                        + "When no intake matches an approvalCode that is a WeCom approval number, returns that approval from "
                        + "the synced WeCom approval records with resolutionStatus=RESOLVED_WECOM_APPROVAL and no testContext "
                        + "unless businessLine is passed.",
                typedSchema().optionalInteger("intakeId", 1, null).optionalText("approvalCode").optionalText("requirementName")
                        .optionalText("keyword").optionalText("businessLine").optionalText("environmentCode")
                        .optionalText("systemName").optionalInteger("limit", 1, 50).build(),
                ToolAnnotations.readOnly(false),
                args -> requirementTestContext(args, catalog));
        registry.register("get_business_line_test_context", "Return access endpoints, SERVER/DB, GitLab, knowledge and involved-system context for testing a business line in one environment.",
                objectSchema(List.of("businessLine"), "environmentCode", "systemName"), ToolAnnotations.readOnly(false),
                args -> businessLineTestContext(args, catalog));
    }

    private void registerGitlabTools(McpToolRegistry registry) {
        registry.register("sync_gitlab_group_repositories", "Locate all accessible repositories in the configured repository root/{gitlabGroupName}; clone missing repositories and safely fetch existing repositories without resetting local work.",
                objectSchema(List.of("businessLine")), ToolAnnotations.additive(true, true),
                this::syncGitlabGroupRepositories);
    }

    /** 系统集成只读查询工具（禅道/Jenkins）：地址与凭据取自系统集成配置，AI 不能提供；全部只读，不触发构建。 */
    private void registerIntegrationQueryTools(McpToolRegistry registry) {
        if (integrationQueryService == null) {
            return;
        }
        registry.register("search_zentao_bugs", "Search ZenTao bugs read-only. Optional productId/executionId scopes the query (falls back to the global list with field filtering when the scoped endpoint is missing); keyword matches title/keywords/id case-insensitively.",
                typedSchema().optionalInteger("productId", 1, null).optionalInteger("executionId", 1, null)
                        .optionalText("keyword").optionalInteger("limit", 1, 50).build(),
                ToolAnnotations.readOnly(true),
                args -> integrationQueryService.searchZentaoBugs(
                        optionalIdLong(args, "productId"), optionalIdLong(args, "executionId"),
                        optionalText(args, "keyword"), optionalPositiveInt(args, "limit")));
        registry.register("get_zentao_bug", "Read one ZenTao bug detail by bugId.",
                typedSchema().requiredInteger("bugId", 1, null).build(), ToolAnnotations.readOnly(true),
                args -> integrationQueryService.getZentaoBug(requireText(args, "bugId")));
        registry.register("get_zentao_story", "Read one ZenTao story detail by storyId.",
                typedSchema().requiredInteger("storyId", 1, null).build(), ToolAnnotations.readOnly(true),
                args -> integrationQueryService.getZentaoStory(requireText(args, "storyId")));
        registry.register("get_zentao_task", "Read one ZenTao task detail by taskId.",
                typedSchema().requiredInteger("taskId", 1, null).build(), ToolAnnotations.readOnly(true),
                args -> integrationQueryService.getZentaoTask(requireText(args, "taskId")));
        registry.register("get_zentao_execution", "Read one ZenTao execution detail by executionId, including its project and product.",
                typedSchema().requiredInteger("executionId", 1, null).build(), ToolAnnotations.readOnly(true),
                args -> integrationQueryService.getZentaoExecution(requireText(args, "executionId")));
        registry.register("list_jenkins_jobs", "List Jenkins jobs at the instance root or below a folder path. Read-only; never triggers builds. Optional instanceId defaults to the first enabled instance configured in system integration.",
                typedSchema().optionalText("instanceId").optionalText("folder").optionalInteger("limit", 1, 200).build(),
                ToolAnnotations.readOnly(true),
                args -> integrationQueryService.listJenkinsJobs(
                        optionalText(args, "instanceId"), optionalText(args, "folder"), optionalPositiveInt(args, "limit")));
        registry.register("get_jenkins_job", "Read one Jenkins job detail (buildable, health, last build) by jobPath like folder/job. Read-only; never triggers builds.",
                objectSchema(List.of("jobPath"), "instanceId"), ToolAnnotations.readOnly(true),
                args -> integrationQueryService.getJenkinsJob(optionalText(args, "instanceId"), requireText(args, "jobPath")));
        registry.register("get_jenkins_build", "Read one Jenkins build detail (result, parameters, duration) by jobPath and buildNumber. Read-only; never triggers builds.",
                typedSchema().requiredText("jobPath").requiredInteger("buildNumber", 1, null).optionalText("instanceId").build(),
                ToolAnnotations.readOnly(true),
                args -> integrationQueryService.getJenkinsBuild(
                        optionalText(args, "instanceId"), requireText(args, "jobPath"), requireText(args, "buildNumber")));
        registry.register("get_jenkins_build_log", "Read a bounded console-log tail of one Jenkins build by jobPath and buildNumber. Read-only; never triggers builds.",
                typedSchema().requiredText("jobPath").requiredInteger("buildNumber", 1, null).optionalText("instanceId")
                        .optionalInteger("lines", 1, 2000).optionalInteger("maxBytes", 1, 262144).build(),
                ToolAnnotations.readOnly(true),
                args -> integrationQueryService.getJenkinsBuildLog(
                        optionalText(args, "instanceId"), requireText(args, "jobPath"), requireText(args, "buildNumber"),
                        optionalPositiveInt(args, "lines"), optionalPositiveInt(args, "maxBytes")));
    }

    /** 可选正整数 ID 参数：缺省返回 null；非法、零或负数拒绝。 */
    private Long optionalIdLong(JsonNode node, String field) {
        Long value = optionalLong(node, field);
        if (value != null && value < 1) {
            throw new IllegalArgumentException("MCP 参数必须为正整数：" + field);
        }
        return value;
    }

    /** 可选正整数参数（数字或整数字符串均可）：缺省返回 null；非法、零或负数拒绝，超出上限由服务收敛。 */
    private Integer optionalPositiveInt(JsonNode node, String field) {
        String value = optionalText(node, field);
        if (value == null) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < 1) {
                throw new IllegalArgumentException("MCP 参数必须为正整数：" + field);
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("MCP 参数必须是数字：" + field);
        }
    }

    private Map<String, Object> searchIntakes(JsonNode args) {
        String approvalCode = optionalText(args, "approvalCode");
        String requirementName = optionalText(args, "requirementName");
        String keyword = optionalText(args, "keyword");
        if (approvalCode == null && requirementName == null && keyword == null) {
            throw new IllegalArgumentException("审批编号、需求名称或关键词至少填写一个");
        }
        int limit = optionalInt(args, "limit", 10, 1, 50);
        List<IntakeSummaryResponse> matches = searchIntakeCandidates(approvalCode, requirementName, keyword, limit);
        // 需求清单零命中：审批编号是企微单号时回退查企微审批同步表（REQ-47e72fa4）。需求名称、关键词不参与同步表匹配。
        McpWecomApprovalFallback.Outcome wecom = matches.isEmpty() ? wecomLookup(approvalCode, "search_intakes") : null;
        if (wecom == null) {
            return Map.of(
                    "count", matches.size(),
                    "limit", limit,
                    "items", matches
            );
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", wecom.found() == null ? 0 : 1);
        result.put("limit", limit);
        if (wecom.found() != null) {
            result.put("source", McpWecomApprovalFallback.SOURCE);
            result.put("items", List.of(wecom.found()));
            result.put("note", wecom.note());
        } else {
            result.put("items", matches);
            result.put("note", McpWecomApprovalFallback.NOT_IN_INTAKE_LIST + "；" + wecom.reason());
        }
        return result;
    }

    /** 需求清单零命中后查企微审批同步表的概要与正文。未装配回退或编号不是企微单号时返回 null，调用方保持原结果。 */
    private McpWecomApprovalFallback.Outcome wecomLookup(String approvalCode, String tool) {
        return wecomApprovalFallback != null && McpWecomApprovalFallback.appliesTo(approvalCode)
                ? wecomApprovalFallback.lookup(approvalCode, tool, currentCaller()) : null;
    }

    /** intakeId 与 approvalCode 二选一。按编号先在需求清单精确匹配；未命中且是企微单号时查同步表（REQ-47e72fa4）。 */
    private Object intakeDetail(JsonNode args) {
        boolean byId = optionalText(args, "intakeId") != null;
        String approvalCode = optionalText(args, "approvalCode");
        if (byId == (approvalCode != null)) {
            throw new IllegalArgumentException("intakeId 与 approvalCode 必须且只能填写一个");
        }
        if (byId) {
            return intakeService.detail(requireLong(args, "intakeId"), null, false);
        }
        IntakeSummaryResponse selected = exactRequirement(approvalCode);
        if (selected != null) {
            return intakeService.detail(selected.id(), null, false);
        }
        McpWecomApprovalFallback.Outcome wecom = wecomLookup(approvalCode, "get_intake_detail");
        if (wecom == null) {
            throw new IllegalArgumentException(McpWecomApprovalFallback.NOT_IN_INTAKE_LIST + "：" + approvalCode);
        }
        if (wecom.found() == null) {
            throw new IllegalArgumentException(McpWecomApprovalFallback.NOT_IN_INTAKE_LIST + "；" + wecom.reason());
        }
        Map<String, Object> synced = wecom.found();
        synced.put("note", wecom.note());
        return synced;
    }

    /** 需求清单按审批编号精确匹配（忽略首尾空白与大小写）。零条返回 null；多条抛错，提示改用 intakeId。 */
    private IntakeSummaryResponse exactRequirement(String approvalCode) {
        String normalized = normalizeText(approvalCode);
        List<IntakeSummaryResponse> exact = searchIntakeCandidates(approvalCode, null, null, 50).stream()
                .filter(item -> normalized.equals(normalizeText(item.approvalCode())))
                .toList();
        if (exact.size() > 1) {
            throw new IllegalArgumentException("审批编号对应多个需求，请改用 intakeId：" + approvalCode);
        }
        return exact.isEmpty() ? null : exact.getFirst();
    }

    private Map<String, Object> requirementTestContext(JsonNode args, McpResourceCatalog catalog) {
        String intakeId = optionalText(args, "intakeId");
        String approvalCode = optionalText(args, "approvalCode");
        String requirementName = optionalText(args, "requirementName");
        String keyword = optionalText(args, "keyword");
        if (intakeId == null && approvalCode == null && requirementName == null && keyword == null) {
            throw new IllegalArgumentException("intakeId、审批编号、需求名称或关键词至少填写一个");
        }

        IntakeDetailResponse detail;
        if (intakeId != null) {
            detail = intakeService.detail(requireLong(args, "intakeId"), null, false);
        } else {
            int limit = optionalInt(args, "limit", 20, 1, 50);
            List<IntakeSummaryResponse> matches = searchIntakeCandidates(approvalCode, requirementName, keyword, limit);
            IntakeSummaryResponse selected = selectSingleRequirement(matches, approvalCode);
            if (selected == null) {
                // 需求清单零命中且审批编号是企微单号：回退查企微审批同步表（REQ-47e72fa4）。多条近似命中不回退。
                McpWecomApprovalFallback.Outcome wecom = matches.isEmpty()
                        ? wecomLookup(approvalCode, "get_requirement_test_context") : null;
                if (wecom != null && wecom.found() != null) {
                    return wecomRequirementContext(args, catalog, wecom.found(), wecom.note());
                }
                Map<String, Object> unresolved = new LinkedHashMap<>();
                unresolved.put("resolutionStatus", matches.isEmpty() ? "NOT_FOUND" : "AMBIGUOUS");
                unresolved.put("criteria", requirementSearchCriteria(approvalCode, requirementName, keyword));
                unresolved.put("count", matches.size());
                unresolved.put("items", matches);
                if (wecom != null) {
                    unresolved.put("note", McpWecomApprovalFallback.NOT_IN_INTAKE_LIST + "；" + wecom.reason());
                }
                return unresolved;
            }
            detail = intakeService.detail(selected.id(), null, false);
        }
        if (detail == null) {
            throw new IllegalArgumentException("需求详情不存在");
        }

        IntakeStructuredData structuredData = detail.structuredData();
        String businessLine = firstNonBlank(
                optionalText(args, "businessLine"),
                structuredData == null ? null : structuredData.businessLineCode(),
                structuredData == null ? null : structuredData.businessLine()
        );
        String environmentCode = optionalText(args, "environmentCode");
        String systemName = optionalText(args, "systemName");

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("resolutionStatus", "RESOLVED");
        context.put("requirement", requirementSummary(detail));
        context.put("testContext", buildBusinessLineTestContext(catalog, businessLine, environmentCode, requestedSystems(detail, systemName)));
        context.put("testingGuidance", testingGuidance());
        return context;
    }

    /** 企微审批同步记录还没有业务线和分支：调用方没指定 businessLine 时没有测试上下文。 */
    private Map<String, Object> wecomRequirementContext(JsonNode args, McpResourceCatalog catalog,
                                                         Map<String, Object> approval, String note) {
        String businessLine = optionalText(args, "businessLine");
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("resolutionStatus", "RESOLVED_WECOM_APPROVAL");
        context.put("source", McpWecomApprovalFallback.SOURCE);
        context.put("inIntakeList", false);
        context.put("requirement", approval);
        context.put("testContext", businessLine == null ? null : buildBusinessLineTestContext(catalog, businessLine,
                optionalText(args, "environmentCode"), requestedSystems(null, optionalText(args, "systemName"))));
        context.put("testingGuidance", testingGuidance());
        context.put("note", note);
        return context;
    }

    private Map<String, Object> businessLineTestContext(JsonNode args, McpResourceCatalog catalog) {
        String businessLine = requireText(args, "businessLine");
        String environmentCode = optionalText(args, "environmentCode");
        String systemName = optionalText(args, "systemName");
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("resolutionStatus", "RESOLVED");
        context.put("testContext", buildBusinessLineTestContext(catalog, businessLine, environmentCode, requestedSystems(null, systemName)));
        context.put("testingGuidance", testingGuidance());
        return context;
    }

    private boolean employeeDatabaseCall(McpCallerContext caller, String tool) {
        return ("run_readonly_query".equals(tool) || McpCapabilityCatalog.BUSINESS_SCHEMA_TOOL.equals(tool))
                && (caller.isEmployee() || !caller.isExternal() && turnToken() != null);
    }

    private McpResourceCatalog visibleCatalog(McpCallerContext caller, McpResourceCatalog catalog) {
        McpResourceCatalog visible = catalog;
        if (caller.isEmployee()) {
            visible = agentDatabases.visible(caller, turnToken(), catalog);
        } else if (caller.isExternal() && mcpAuthorizationService != null) {
            visible = mcpAuthorizationService.filterCatalogForCaller(caller, catalog);
        }
        // REQ-f28567e3：平台任务轮次再按 @ 的人的角色收窄一次，与外部调用方同一口径——角色看不到的业务线、环境和目标不出现。
        // 只问平台任务轮次的策略：受控协作轮次用不到目录类工具，不必多查一次协作执行。
        var im = caller.isExternal() || imTurnToolPolicy == null ? null : imTurnToolPolicy.restrictedTools(turnToken());
        if (im != null && im.isPresent() && mcpAuthorizationService != null) {
            visible = mcpAuthorizationService.filterCatalogForGrant(im.get().requesterGrant(), visible);
        }
        return visible;
    }

    private Map<String, Object> listTargetsForCurrentCaller(McpResourceCatalog catalog) {
        McpCallerContext caller = currentCaller();
        McpResourceCatalog effective = visibleCatalog(caller, catalog);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("businessLines", effective.businessLines().stream().map(this::businessLineSummary).toList());
        result.put("environments", effective.environments());
        result.put("databaseTargets", effective.databaseTargets().stream().map(target -> databaseTargetSummary(effective, target)).toList());
        result.put("serverTargets", effective.serverTargets().stream().map(target -> serverTargetSummary(effective, target)).toList());
        result.put("knowledge", effective.knowledge());
        result.put("gitlab", effective.gitlab());
        return McpToolRegistry.kubernetesSection(result, effective.kubernetesTargets());
    }

    private Map<String, Object> businessLineContext(JsonNode args, McpResourceCatalog catalog) {
        McpCallerContext caller = currentCaller();
        McpResourceCatalog effective = visibleCatalog(caller, catalog);
        McpResourceCatalog.BusinessLine matched = findBusinessLine(effective, requireText(args, "businessLine"));
        if (matched == null) {
            throw new IllegalArgumentException("业务线不存在或无权访问：" + requireText(args, "businessLine"));
        }
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("businessLine", businessLineSummary(matched));
        if (args.path("includeRepositories").asBoolean(false)) {
            if (repositoryDiscoveryDenial(caller) != null) {
                throw new org.springframework.security.access.AccessDeniedException("未授权仓库发现");
            }
            context.put("projectPaths", repositoryReader.projectPaths(matched.code()));
        }
        putSharedContext(context, effective, matched);
        return context;
    }

    /** REQ-a365eca5：数据字典。只执行服务端固定的元数据语句，连接方式与 run_readonly_query 相同。 */
    private void registerSchemaTool(McpToolRegistry registry, McpResourceCatalog catalog) {
        DatabaseDiagnosticService schemaService = schemaServiceFactory != null ? schemaServiceFactory.apply(catalog)
                : new DatabaseDiagnosticService(catalog, new cn.aslight.workhub.mcp.security.SqlPolicyGuard(),
                new cn.aslight.workhub.mcp.security.SecretResolver(), McpAuditLogger.defaultLogger(objectMapper));
        registry.register(McpCapabilityCatalog.BUSINESS_SCHEMA_TOOL,
                "Data dictionary of a business line's database: list tables with schema, comment, estimated rows and column count "
                        + "(keyword filters names and comments, paged by offset/limit), or pass tables (up to 20, optionally schema.table) "
                        + "to get each table's columns and declared foreign keys in the same call. Use it before writing SQL instead of "
                        + "SHOW/DESC or information_schema queries. Results are cached for 24 hours (cached=true means no query ran); "
                        + "fetchedAt is when the metadata was read. rowEstimate is the storage engine's estimate and is null for views; "
                        + "foreignKeys only covers relationships declared in the database. Without targetKey the business line's single database target in that "
                        + "environment is used; pass targetKey when the error lists several. profileKey defaults to readonly. Without schema all non-system schemas "
                        + "are listed; rowEstimate is null for views. The tool never accepts caller SQL.",
                typedSchema().requiredText("businessLine").requiredText("environmentCode").optionalText("targetKey")
                        .optionalText("profileKey").optionalText("schema").optionalText("keyword").optionalText("tables")
                        .optionalInteger("offset", 0, null).optionalInteger("limit", 1, 500).build(),
                ToolAnnotations.readOnly(true),
                args -> describeBusinessSchema(args, catalog, schemaService));
    }

    /** 目标只从调用方可见的目录里选；缺省目标不唯一时列出让调用方指定，归属在库里再核一遍。 */
    private Map<String, Object> describeBusinessSchema(JsonNode args, McpResourceCatalog catalog,
                                                       DatabaseDiagnosticService schemaService) {
        McpCallerContext caller = currentCaller();
        McpResourceCatalog effective = visibleCatalog(caller, catalog);
        String businessLine = requireText(args, "businessLine");
        McpResourceCatalog.BusinessLine matched = findBusinessLine(effective, businessLine);
        if (matched == null) {
            throw new IllegalArgumentException("业务线不存在或无权访问：" + businessLine);
        }
        String environmentCode = requireText(args, "environmentCode");
        // 参数都是本地的校验，先于目标选择：参数写错时不管目标是否唯一都能先报出来。
        String targetKey = optionalText(args, "targetKey");
        String profileKey = optionalText(args, "profileKey");
        String schema = optionalText(args, "schema");
        String keyword = optionalText(args, "keyword");
        List<String> tables = optionalCsv(args, "tables");
        Integer offset = args.hasNonNull("offset") ? optionalInt(args, "offset", 0, 0, Integer.MAX_VALUE) : null;
        Integer limit = args.hasNonNull("limit") ? optionalInt(args, "limit", 200, 1, 500) : null;
        List<McpResourceCatalog.DatabaseTarget> candidates = effective.databaseTargets().stream()
                .filter(target -> target.publicResource() || matchesBusinessLine(target.businessLineCodes(), matched))
                .filter(target -> environmentCode.equalsIgnoreCase(target.environmentCode()))
                .toList();
        McpResourceCatalog.DatabaseTarget target;
        if (targetKey != null) {
            target = candidates.stream().filter(item -> item.key().equals(targetKey)).findFirst().orElse(null);
            if (target == null) {
                throw new IllegalArgumentException("数据库目标不存在或不属于该业务线与环境：" + targetKey);
            }
        } else if (candidates.isEmpty()) {
            throw new IllegalArgumentException("该业务线环境没有数据库目标：" + BusinessLineLabels.format(matched.code(), matched.name())
                    + " " + environmentCode);
        } else if (candidates.size() > 1) {
            throw new IllegalArgumentException("该业务线环境有多个数据库目标，请用 targetKey 指定："
                    + candidates.stream().map(item -> item.key() + "（" + item.name() + "）").toList());
        } else {
            target = candidates.getFirst();
        }
        var request = new DatabaseDiagnosticService.SchemaRequest(
                target,
                profileKey,
                matched.code(),
                environmentCode,
                schema,
                keyword,
                tables.isEmpty() ? null : tables,
                offset,
                limit);
        return caller.isEmployee() ? agentDatabases.describe(caller, turnToken(), this::currentCatalog, request, schemaService)
                : schemaService.describeBusinessSchema(request);
    }

    /** 仓库发现的前置条件；返回不可用的原因，可用时返回 null。 */
    private String repositoryDiscoveryDenial(McpCallerContext caller) {
        if (repositoryReader == null || repositoryFileService == null || !repositoryFileService.enabled()) {
            return "仓库读取功能未启用";
        }
        if (caller.isExternal() && (mcpAuthorizationService == null
                || mcpAuthorizationService.grantFor(caller).allowedTools().stream().noneMatch(McpCapabilityCatalog::isRepositoryRead))) {
            return "当前角色未获授代码仓库读取工具";
        }
        return null;
    }

    /** 业务线的访问地址、GitLab、知识库、库目标和服务器目标；get_business_line_context 与排查上下文共用。 */
    private void putSharedContext(Map<String, Object> context, McpResourceCatalog effective,
                                  McpResourceCatalog.BusinessLine matched) {
        context.put("accessEndpoints", accessEndpointSummaries(matched.code(), null));
        context.put("gitlab", gitlabContext(effective, matched));
        context.put("knowledge", knowledgeContext(effective, matched));
        context.put("databaseTargets", effective.databaseTargets().stream()
                .filter(target -> target.publicResource() || matchesBusinessLine(target.businessLineCodes(), matched))
                .map(target -> databaseTargetSummary(effective, target))
                .toList());
        context.put("serverTargets", effective.serverTargets().stream()
                .filter(target -> target.publicResource() || matchesBusinessLine(target.businessLineCodes(), matched))
                .map(target -> serverTargetSummary(effective, target))
                .toList());
        putKubernetesTargets(context, effective, matched, null);
    }

    /** REQ-78c9b901：K8s 目标段，有登记才带。targetEnvironmentCode 为空时按业务线，否则再按环境收窄。 */
    private void putKubernetesTargets(Map<String, Object> context, McpResourceCatalog effective,
                                      McpResourceCatalog.BusinessLine matched, String targetEnvironmentCode) {
        McpToolRegistry.kubernetesSection(context, effective.kubernetesTargets().stream()
                .filter(target -> matchesBusinessLine(target.businessLineCodes(), matched))
                .filter(target -> matchesEnvironment(target.environmentCode(), targetEnvironmentCode))
                .toList());
    }

    /** REQ-a365eca5：排查上下文。目录过滤、业务线匹配和共用信息与 get_business_line_context 走同一段代码。 */
    private Map<String, Object> troubleshootingContext(JsonNode args, McpResourceCatalog catalog) {
        McpCallerContext caller = currentCaller();
        McpResourceCatalog effective = visibleCatalog(caller, catalog);
        String businessLine = requireText(args, "businessLine");
        McpResourceCatalog.BusinessLine matched = findBusinessLine(effective, businessLine);
        if (matched == null) {
            throw new IllegalArgumentException("业务线不存在或无权访问：" + businessLine);
        }
        String environmentCode = requireText(args, "environmentCode").toUpperCase(Locale.ROOT);
        McpResourceCatalog.Environment environment = effective.environments().stream()
                .filter(item -> environmentCode.equalsIgnoreCase(item.code()))
                .findFirst().orElse(null);
        if (environment == null || !environment.enabled()) {
            throw new IllegalArgumentException("环境不存在或无权访问：" + requireText(args, "environmentCode"));
        }
        Long intakeId = null;
        if (args.hasNonNull("intakeId")) {
            intakeId = requireLong(args, "intakeId");
            if (intakeId < 1) {
                throw new IllegalArgumentException("intakeId 必须是正整数");
            }
        }
        Map<String, Object> requirement = null;
        if (intakeId != null) {
            // 需求段与 get_requirement_test_context 同源；没有该工具授权的调用方不能借这里读到需求内容。
            if (caller.isExternal() && (mcpAuthorizationService == null
                    || !mcpAuthorizationService.isToolVisible(caller, "get_requirement_test_context"))) {
                throw new org.springframework.security.access.AccessDeniedException("当前角色未获授 get_requirement_test_context，无法附带需求上下文");
            }
            requirement = requirementSection(intakeId, requireText(args, "environmentCode"), catalog);
            // 仓库的分支要按这个需求来选；需求不属于这条业务线时每个仓库都会失败，不如直接说明原因。
            // 需求可能只登记了业务线名称，判定口径与需求测试上下文相同：编码优先，其次名称。
            Map<?, ?> summary = requirement.get("requirement") instanceof Map<?, ?> details ? details : Map.of();
            McpResourceCatalog.BusinessLine owner = findBusinessLine(catalog, firstNonBlank(
                    summary.get("businessLineCode") == null ? null : summary.get("businessLineCode").toString(),
                    summary.get("businessLine") == null ? null : summary.get("businessLine").toString()));
            if (owner != null && !owner.code().equalsIgnoreCase(matched.code())) {
                throw new IllegalArgumentException("需求 " + intakeId + " 不属于业务线 "
                        + BusinessLineLabels.format(matched.code(), matched.name()) + "，请核对 businessLine 与 intakeId");
            }
        }

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("businessLine", businessLineSummary(matched));
        putSharedContext(context, effective, matched);
        context.put("environmentCode", environment.code().toUpperCase(Locale.ROOT));
        String denial = repositoryDiscoveryDenial(caller);
        if (denial == null) {
            context.put("repositories", troubleshootingContextService.repositories(catalog, matched.code(), environmentCode, intakeId));
        } else {
            Map<String, Object> section = new LinkedHashMap<>();
            section.put("available", false);
            section.put("reason", denial);
            section.put("items", List.of());
            context.put("repositories", section);
        }
        // 只留这个环境里的 K8s 目标
        context.remove("kubernetesTargets");
        putKubernetesTargets(context, effective, matched, environmentCode);
        TroubleshootingContextService.LogScopes logScopes = troubleshootingContextService.logScopes(matched.code(), environmentCode);
        context.put("logScopes", logScopes.items());
        String note = logScopeNote(logScopes, context.containsKey("kubernetesTargets"));
        if (note != null) {
            context.put("logScopeNote", note);
        }
        if (requirement != null) {
            context.put("requirement", requirement);
        }
        context.put("generatedAt", Instant.now().toString());
        return context;
    }

    /**
     * REQ-78c9b901：排查上下文里的日志提示。测试环境的 K8s 应用日志不进 ELK，这是设计如此而不是缺配置：有 K8s 目标时把数据库和 Pod 日志
     * 两条读取路径直接写出来，免得调用方反复试探 search_business_logs，或把“没有 ELK”当缺陷报给用户。没有 K8s 目标时说明照旧。
     */
    private String logScopeNote(TroubleshootingContextService.LogScopes logScopes, boolean kubernetes) {
        String kubernetesLogs = "K8s 上的应用用 read_k8s_pod_logs 读 Pod 日志、list_k8s_events 看事件，目标见 kubernetesTargets；"
                + "只能读 Pod 里还留着的日志，没有历史日志检索。";
        if (logScopes.note() == null) {
            return kubernetes ? kubernetesLogs : null;
        }
        if (!kubernetes || !logScopes.items().isEmpty()) {
            // 没有 K8s 目标，或启用了多个 ELK 范围：沿用原说明，有 K8s 目标时补一句去向
            return logScopes.note() + (kubernetes ? kubernetesLogs : "");
        }
        return "该环境有 K8s 目标、没有登记 ELK 日志范围，排查不依赖 ELK：数据库用 run_readonly_query，目标见 databaseTargets；"
                + kubernetesLogs + "search_business_logs 会拒绝查询，不必尝试，也不用补登记 ELK 范围。";
    }

    /** 与调用 get_requirement_test_context（只传 intakeId 和 environmentCode）的结果相同。 */
    private Map<String, Object> requirementSection(long intakeId, String environmentCode, McpResourceCatalog catalog) {
        ObjectNode requirementArgs = objectMapper.createObjectNode();
        requirementArgs.put("intakeId", Long.toString(intakeId));
        requirementArgs.put("environmentCode", environmentCode);
        return requirementTestContext(requirementArgs, catalog);
    }

    private List<IntakeSummaryResponse> searchIntakeCandidates(String approvalCode,
                                                               String requirementName,
                                                               String keyword,
                                                               int limit) {
        return intakeService.search(approvalCode, requirementName, keyword, limit);
    }

    private IntakeSummaryResponse selectSingleRequirement(List<IntakeSummaryResponse> matches, String approvalCode) {
        if (matches.size() == 1) {
            return matches.getFirst();
        }
        String normalizedApprovalCode = normalizeText(approvalCode);
        if (normalizedApprovalCode.isEmpty()) {
            return null;
        }
        List<IntakeSummaryResponse> exactMatches = matches.stream()
                .filter(item -> normalizedApprovalCode.equals(normalizeText(item.approvalCode())))
                .toList();
        return exactMatches.size() == 1 ? exactMatches.getFirst() : null;
    }

    private Map<String, Object> requirementSummary(IntakeDetailResponse detail) {
        IntakeStructuredData structuredData = detail.structuredData();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("intakeId", detail.id());
        summary.put("approvalCode", structuredData == null ? null : structuredData.approvalCode());
        summary.put("requirementName", structuredData == null ? null : structuredData.requirementName());
        summary.put("requirementSummary", structuredData == null ? null : structuredData.requirementSummary());
        summary.put("businessLineCode", structuredData == null ? null : structuredData.businessLineCode());
        summary.put("businessLine", structuredData == null ? null : structuredData.businessLine());
        summary.put("developmentBranchName", structuredData == null ? null : structuredData.developmentBranchName());
        summary.put("zentaoUrl", structuredData == null ? null : structuredData.zentaoUrl());
        summary.put("demandStatus", detail.demandStatus());
        summary.put("involvedSystems", detail.involvedSystems());
        summary.put("relatedWorkItems", detail.relatedWorkItems());
        return summary;
    }

    private Map<String, Object> buildBusinessLineTestContext(McpResourceCatalog catalog,
                                                             String businessLine,
                                                             String environmentCode,
                                                             List<String> requestedSystems) {
        McpCallerContext caller = currentCaller();
        McpResourceCatalog effectiveCatalog = visibleCatalog(caller, catalog);
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("requestedBusinessLine", businessLine);
        context.put("environmentCode", environmentCode);
        context.put("requestedSystems", requestedSystems);

        McpResourceCatalog.BusinessLine matched = findBusinessLine(effectiveCatalog, businessLine);
        context.put("businessLineLookupStatus", matched == null ? "NOT_FOUND" : "FOUND");
        if (matched == null) {
            context.put("businessLine", null);
            context.put("databaseTargets", List.of());
            context.put("serverTargets", List.of());
            return context;
        }

        context.put("businessLine", businessLineSummary(matched));
        context.put("environment", environmentSummary(effectiveCatalog, environmentCode));
        context.put("accessEndpoints", accessEndpointSummaries(matched.code(), environmentCode));
        context.put("gitlab", gitlabContext(effectiveCatalog, matched));
        context.put("knowledge", knowledgeContext(effectiveCatalog, matched));
        context.put("databaseTargets", effectiveCatalog.databaseTargets().stream()
                .filter(target -> target.publicResource() || matchesBusinessLine(target.businessLineCodes(), matched))
                .filter(target -> matchesEnvironment(target.environmentCode(), environmentCode))
                .filter(target -> matchesSystems(target.systemNames(), requestedSystems))
                .map(target -> databaseTargetSummary(effectiveCatalog, target))
                .toList());
        context.put("serverTargets", effectiveCatalog.serverTargets().stream()
                .filter(target -> target.publicResource() || matchesBusinessLine(target.businessLineCodes(), matched))
                .filter(target -> matchesEnvironment(target.environmentCode(), environmentCode))
                .filter(target -> matchesSystems(target.systemNames(), requestedSystems))
                .map(target -> serverTargetSummary(effectiveCatalog, target))
                .toList());
        putKubernetesTargets(context, effectiveCatalog, matched, environmentCode);
        return context;
    }

    /** REQ-78c9b901：K8s 只读工具。只访问目标登记过的工作负载；令牌按 clusterId 在调用时解密，不进目录也不进结果。 */
    private void registerKubernetesTools(McpToolRegistry registry, McpResourceCatalog catalog) {
        if (kubernetesService == null) {
            return;
        }
        KubernetesDiagnosticService diagnostics = kubernetesService.diagnostics();
        String scope = "targetKey comes from kubernetesTargets (list_mcp_targets, get_business_line_context or "
                + "get_troubleshooting_context) and workload must be one of its workloads. Read-only: GET requests only, "
                + "never exec, port-forward or scale. ";
        registry.register(McpCapabilityCatalog.K8S_WORKLOAD_STATUS_TOOL,
                "Read the Deployment status and pod summary of one registered workload on a Kubernetes target. " + scope
                        + "Pods are verified through the ReplicaSet chain of the Deployment; pods that cannot be verified are not returned. "
                        + "Start here to get podRef and container names before list_k8s_events or read_k8s_pod_logs.",
                typedSchema().requiredText("targetKey").requiredText("workload").optionalText("profileKey").build(),
                ToolAnnotations.readOnly(true),
                args -> {
                    K8sCall call = k8sCall(args, catalog, null);
                    return diagnostics.workloadStatus(call.connection(), call.target().namespace(), call.workload(), call.limits());
                });
        registry.register(McpCapabilityCatalog.K8S_EVENTS_TOOL,
                "Read events of one registered workload on a Kubernetes target, newest first: the Deployment itself and its "
                        + "pods, or only podRef when given. " + scope + "maxEvents only lowers the target profile's limit; "
                        + "truncated true means the list is incomplete, narrow with podRef.",
                typedSchema().requiredText("targetKey").requiredText("workload").optionalText("podRef")
                        .optionalInteger("maxEvents", 1, KubernetesDiagnosticService.MAX_EVENTS).optionalText("profileKey").build(),
                ToolAnnotations.readOnly(true),
                args -> {
                    K8sCall call = k8sCall(args, catalog,
                            optionalInt(args, "maxEvents", KubernetesDiagnosticService.MAX_EVENTS, 1, KubernetesDiagnosticService.MAX_EVENTS));
                    return diagnostics.events(call.connection(), call.target().namespace(), call.workload(),
                            optionalText(args, "podRef"), call.limits());
                });
        registry.register(McpCapabilityCatalog.K8S_POD_LOGS_TOOL,
                "Tail the log of one container of a pod that belongs to a registered workload on a Kubernetes target. " + scope
                        + "podRef comes from get_k8s_workload_status; container may be omitted for single-container pods. "
                        + "previous=true reads the last terminated instance. lines and sinceSeconds are capped by the target profile "
                        + "(maxLines, 30 minutes). Content is masked on the server. available false with reason means the container is "
                        + "not started yet; previousAvailable false means there is no previous instance.",
                typedSchema().requiredText("targetKey").requiredText("workload").requiredText("podRef").optionalText("container")
                        .optionalBoolean("previous").optionalInteger("lines", 1, KubernetesDiagnosticService.MAX_LINES)
                        .optionalInteger("sinceSeconds", 1, KubernetesDiagnosticService.MAX_SINCE_SECONDS).optionalText("profileKey").build(),
                ToolAnnotations.readOnly(true),
                args -> {
                    K8sCall call = k8sCall(args, catalog, null);
                    return diagnostics.podLogs(call.connection(), call.target().namespace(), call.workload(),
                            requireText(args, "podRef"), optionalText(args, "container"),
                            Boolean.TRUE.equals(optionalBooleanValue(args, "previous")),
                            optionalInt(args, "lines", KubernetesDiagnosticService.DEFAULT_MAX_LINES, 1, KubernetesDiagnosticService.MAX_LINES),
                            optionalInt(args, "sinceSeconds", KubernetesDiagnosticService.DEFAULT_SINCE_SECONDS, 1,
                                    KubernetesDiagnosticService.MAX_SINCE_SECONDS),
                            call.limits());
                });
    }

    private record K8sCall(McpResourceCatalog.KubernetesTarget target,
                           KubernetesConnection connection,
                           String workload,
                           KubernetesDiagnosticService.Limits limits) {
    }

    /** 解析目标与工作负载，按 profile 收敛限额；maxEvents 只能在 profile 之内再调小。 */
    private K8sCall k8sCall(JsonNode args, McpResourceCatalog catalog, Integer maxEvents) {
        McpResourceCatalog.KubernetesTarget target = catalog.requireKubernetesTarget(requireText(args, "targetKey"));
        String workload = requireText(args, "workload");
        if (!target.workloads().contains(workload)) {
            throw new IllegalArgumentException("工作负载未登记在该 K8s 目标里：" + workload
                    + "，可读取：" + String.join("、", target.workloads()));
        }
        McpResourceCatalog.KubernetesProfile profile = target.requireProfile(optionalText(args, "profileKey"));
        KubernetesDiagnosticService.Limits limits = new KubernetesDiagnosticService.Limits(profile.maxLines(),
                profile.timeoutSeconds(), profile.maxBytes(), maxEvents == null ? profile.maxEvents() : Math.min(maxEvents, profile.maxEvents()));
        return new K8sCall(target, kubernetesService.connection(target.clusterId()), workload, limits);
    }

    private List<Map<String, Object>> accessEndpointSummaries(String businessLineCode, String environmentCode) {
        if (businessLineAccessConfigMapper == null || businessLineCode == null || businessLineCode.isBlank()) {
            return List.of();
        }
        List<BusinessLineAccessConfigEntity> configs =
                businessLineAccessConfigMapper.findByBusinessLineCodes(List.of(businessLineCode));
        if (configs == null || configs.isEmpty()) {
            return List.of();
        }
        return configs.stream()
                .filter(config -> Boolean.TRUE.equals(config.getEnabled()))
                .filter(config -> matchesEnvironment(config.getEnvironmentCode(), environmentCode))
                .map(this::accessEndpointSummary)
                .toList();
    }

    private Map<String, Object> accessEndpointSummary(BusinessLineAccessConfigEntity config) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("environmentCode", config.getEnvironmentCode());
        summary.put("endpointType", config.getEndpointType());
        summary.put("endpointName", config.getEndpointName());
        summary.put("endpointUrl", config.getEndpointUrl());
        summary.put("pathPrefix", config.getPathPrefix());
        summary.put("effectiveUrl", resolveEffectiveUrl(config.getEndpointUrl(), config.getPathPrefix()));
        boolean passwordConfigured = config.getLoginPasswordEncrypted() != null && !config.getLoginPasswordEncrypted().isBlank();
        summary.put("loginPasswordConfigured", passwordConfigured);
        // 登录凭据原文返回供 AI 黑盒登录测试，不按环境或调用者限制，角色授权的生产环境开关不适用于此。
        if (config.getLoginUsername() != null) {
            summary.put("loginUsername", config.getLoginUsername());
        }
        if (passwordConfigured && mcpCryptoService != null) {
            summary.put("loginPassword", mcpCryptoService.decrypt(config.getLoginPasswordEncrypted()));
        }
        return summary;
    }

    private String resolveEffectiveUrl(String endpointUrl, String pathPrefix) {
        if (endpointUrl == null || pathPrefix == null || pathPrefix.isBlank()) {
            return endpointUrl;
        }
        String baseUrl = endpointUrl.endsWith("/")
                ? endpointUrl.substring(0, endpointUrl.length() - 1)
                : endpointUrl;
        String normalizedPrefix = pathPrefix.startsWith("/") ? pathPrefix : "/" + pathPrefix;
        return baseUrl + normalizedPrefix;
    }

    private Map<String, Object> businessLineSummary(McpResourceCatalog.BusinessLine businessLine) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("code", businessLine.code());
        summary.put("name", businessLine.name());
        summary.put("gitlabGroupName", businessLine.gitlabGroupName());
        summary.put("involvedSystems", businessLine.involvedSystems());
        summary.put("globalSystems", businessLine.globalSystems());
        summary.put("enabled", businessLine.enabled());
        return summary;
    }

    private Map<String, Object> environmentSummary(McpResourceCatalog catalog, String environmentCode) {
        if (environmentCode == null) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("lookupStatus", "NOT_SPECIFIED");
            summary.put("availableEnvironments", catalog.environments());
            return summary;
        }
        return catalog.environments().stream()
                .filter(environment -> normalizeText(environmentCode).equals(normalizeText(environment.code())))
                .findFirst()
                .<Map<String, Object>>map(environment -> {
                    Map<String, Object> summary = new LinkedHashMap<>();
                    summary.put("lookupStatus", "FOUND");
                    summary.put("code", environment.code());
                    summary.put("name", environment.name());
                    summary.put("production", environment.production());
                    summary.put("enabled", environment.enabled());
                    return summary;
                })
                .orElseGet(() -> {
                    Map<String, Object> summary = new LinkedHashMap<>();
                    summary.put("lookupStatus", "NOT_FOUND");
                    summary.put("code", environmentCode);
                    summary.put("availableEnvironments", catalog.environments());
                    return summary;
                });
    }

    private Map<String, Object> gitlabContext(McpResourceCatalog catalog, McpResourceCatalog.BusinessLine businessLine) {
        Map<String, Object> context = new LinkedHashMap<>(catalog.gitlab());
        context.put("gitlabGroupName", businessLine.gitlabGroupName());
        if (businessLine.gitlabGroupName() != null && !businessLine.gitlabGroupName().isBlank()) {
            context.put("codeWorkspaceRoot", WorkhubPaths.namespace(WorkhubPaths.repositories(catalog.knowledge()), businessLine.gitlabGroupName().trim()).toString());
        }
        return context;
    }

    private Map<String, Object> knowledgeContext(McpResourceCatalog catalog, McpResourceCatalog.BusinessLine businessLine) {
        Map<String, Object> context = new LinkedHashMap<>(catalog.knowledge());
        Path path = WorkhubPaths.businessLineArchive(context, businessLine.code(), businessLine.name());
        if (path != null) context.put("businessLineWikiRoot", path.toString());
        return context;
    }

    private Map<String, Object> databaseTargetSummary(McpResourceCatalog catalog, McpResourceCatalog.DatabaseTarget target) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("key", target.key());
        summary.put("publicResource", target.publicResource());
        summary.put("featureTags", target.featureTags());
        summary.put("businessLineCode", target.businessLineCode());
        summary.put("businessLineCodes", target.businessLineCodes());
        summary.put("businessLineLabel", catalog.businessLineLabel(target.businessLineCode()));
        summary.put("businessLineLabels", catalog.businessLineLabels(target.businessLineCodes()));
        summary.put("environmentCode", target.environmentCode());
        summary.put("name", target.name());
        summary.put("systemName", target.systemName());
        summary.put("systemNames", target.systemNames());
        summary.put("schema", target.schema());
        if (currentCaller().isEmployee()) {
            summary.put("maskingStage", target.featureTags().stream().anyMatch(AgentDatabaseSettings.TAG::equalsIgnoreCase)
                    ? "DATABASE_VIEW" : "APPLICATION");
        }
        summary.put("profiles", target.profiles().stream().map(McpResourceCatalog.DatabaseTarget.DatabaseProfile::key).toList());
        return summary;
    }

    private Map<String, Object> serverTargetSummary(McpResourceCatalog catalog, McpResourceCatalog.ServerTarget target) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("key", target.key());
        summary.put("publicResource", target.publicResource());
        summary.put("featureTags", target.featureTags());
        summary.put("businessLineCode", target.businessLineCode());
        summary.put("businessLineCodes", target.businessLineCodes());
        summary.put("businessLineLabel", catalog.businessLineLabel(target.businessLineCode()));
        summary.put("businessLineLabels", catalog.businessLineLabels(target.businessLineCodes()));
        summary.put("environmentCode", target.environmentCode());
        summary.put("name", target.name());
        summary.put("systemName", target.systemName());
        summary.put("systemNames", target.systemNames());
        summary.put("allowedServices", target.allowedServices());
        summary.put("allowedLogPaths", target.allowedLogPaths());
        summary.put("profiles", target.profiles().stream().map(McpResourceCatalog.ServerTarget.ServerProfile::key).toList());
        return summary;
    }

    private Map<String, Object> requirementSearchCriteria(String approvalCode, String requirementName, String keyword) {
        Map<String, Object> criteria = new LinkedHashMap<>();
        criteria.put("approvalCode", approvalCode);
        criteria.put("requirementName", requirementName);
        criteria.put("keyword", keyword);
        return criteria;
    }

    private List<String> requestedSystems(IntakeDetailResponse detail, String systemName) {
        List<String> systems = new ArrayList<>();
        if (detail != null && detail.involvedSystems() != null) {
            detail.involvedSystems().forEach(value -> addUnique(systems, value));
        }
        addUnique(systems, systemName);
        return systems;
    }

    private List<String> testingGuidance() {
        return List.of(
                "需求测试优先以需求关联业务线解析 SERVER/DB 资源；环境未指定时必须先确认环境后再请求服务或查库。",
                "数据库仅使用 run_readonly_query 和 readonly profile 查询；不得写库或修改测试数据。",
                "不通过网关时，先用 serverTargets 的 targetKey/profile/allowedServices/allowedLogPaths 确认服务状态和日志入口，再直接请求对应服务。",
                "读取部署目录或启动脚本时，先确认 serverTargets.allowedLogPaths，再调用 list_server_directory/read_server_file；默认 /mnt，其他目录须用户明确授权，空白名单关闭，不执行文件。",
                "分支为空或部署版本不明时，先结合需求 developmentBranchName、服务日志和部署信息确认测试环境是否已发对应分支。"
        );
    }

    private McpResourceCatalog.BusinessLine findBusinessLine(McpResourceCatalog catalog, String businessLine) {
        String normalized = normalizeText(businessLine);
        if (normalized.isEmpty()) {
            return null;
        }
        return catalog.businessLines().stream()
                .filter(item -> normalized.equals(normalizeText(item.code()))
                        || normalized.equals(normalizeText(item.name()))
                        || normalized.equals(normalizeText(item.gitlabGroupName())))
                .findFirst()
                .orElse(null);
    }

    private boolean matchesBusinessLine(List<String> values, McpResourceCatalog.BusinessLine businessLine) {
        List<String> aliases = List.of(
                nullToEmpty(businessLine.code()),
                nullToEmpty(businessLine.name()),
                nullToEmpty(businessLine.gitlabGroupName())
        ).stream()
                .map(this::normalizeText)
                .filter(value -> !value.isBlank())
                .toList();
        if (aliases.isEmpty()) {
            return false;
        }
        return values.stream()
                .map(this::normalizeText)
                .filter(value -> !value.isBlank())
                .anyMatch(aliases::contains);
    }

    private boolean matchesEnvironment(String targetEnvironmentCode, String requestedEnvironmentCode) {
        return requestedEnvironmentCode == null
                || normalizeText(requestedEnvironmentCode).equals(normalizeText(targetEnvironmentCode));
    }

    private boolean matchesSystems(List<String> targetSystems, List<String> requestedSystems) {
        if (requestedSystems == null || requestedSystems.isEmpty() || targetSystems == null || targetSystems.isEmpty()) {
            return true;
        }
        return targetSystems.stream()
                .map(this::normalizeText)
                .anyMatch(target -> requestedSystems.stream()
                        .map(this::normalizeText)
                        .anyMatch(target::equals));
    }

    private Map<String, Object> syncGitlabGroupRepositories(JsonNode args) {
        GitlabRepositoryService.GitlabRepositoryBundle bundle =
                gitlabRepositoryService.resolveAndFetchGroup(requireText(args, "businessLine"));
        return Map.of(
                "gitlabGroupName", bundle.gitlabGroupName(),
                "localRoot", bundle.localRoot().toString(),
                "repositoryCount", bundle.repositories().size(),
                "repositories", bundle.repositories().stream()
                        .map(repository -> Map.of(
                                "repositoryUrl", repository.repositoryUrl(),
                                "localPath", repository.localPath().toString()
                        ))
                        .toList()
        );
    }

    private String renderText(Object value) {
        if (value instanceof String text) {
            return text;
        }
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (IOException ex) {
            throw new IllegalArgumentException("MCP 工具结果无法序列化", ex);
        }
    }

    private ObjectNode errorNode(Exception ex) {
        ObjectNode error = objectMapper.createObjectNode();
        int code = ex instanceof UnsupportedOperationException ? -32601
                : ex instanceof IllegalArgumentException ? -32602 : -32603;
        error.put("code", code);
        error.put("message", ex.getMessage() == null ? "MCP 请求处理失败" : ex.getMessage());
        error.set("data", objectMapper.valueToTree(Map.of("exception", ex.getClass().getName())));
        return error;
    }

    private HttpResponse jsonErrorResponse(int status, JsonNode id, int code, String message) {
        return jsonErrorResponse(status, id, code, message, null);
    }

    private HttpResponse jsonErrorResponse(int status, JsonNode id, int code, String message, Map<String, Object> data) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id == null ? NullNode.getInstance() : id);
        ObjectNode error = objectMapper.createObjectNode();
        error.put("code", code);
        error.put("message", message);
        if (data != null) {
            error.set("data", objectMapper.valueToTree(data));
        }
        response.set("error", error);
        return new HttpResponse(status, writeJson(response));
    }

    private String writeJson(JsonNode value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (IOException ex) {
            throw new IllegalStateException("MCP 响应无法序列化", ex);
        }
    }

    public record HttpResponse(int status, String body) {
    }

    private String requireText(JsonNode node, String field) {
        String value = optionalText(node, field);
        if (value == null) {
            throw new IllegalArgumentException("MCP 参数缺少字段：" + field);
        }
        return value;
    }

    private McpIntakeAttachmentReader.Reply readIntakeAttachment(JsonNode args, boolean download) {
        boolean external = currentCaller().isExternal();
        if (external && mcpExternalOutputMasker == null) {
            throw new IllegalStateException("附件脱敏服务尚未就绪");
        }
        return attachmentReader.read(args, download, external ? mcpExternalOutputMasker : null);
    }

    private Long requireLong(JsonNode node, String field) {
        String value = requireText(node, field);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("MCP 参数必须是数字：" + field, ex);
        }
    }

    private Long optionalLong(JsonNode args, String name) {
        String value = optionalText(args, name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("MCP 参数必须是数字：" + name, ex);
        }
    }

    /** 可选布尔参数：接受布尔值，也接受 "true"/"false" 文本；缺省为 null。 */
    private Boolean optionalBooleanValue(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return null;
        var value = node.path(field);
        if (value.isBoolean()) return value.booleanValue();
        String text = value.asText("");
        return text.isBlank() ? null : Boolean.parseBoolean(text.trim());
    }

    private String optionalText(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String value = node.path(field).asText(null);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    private List<String> optionalCsv(JsonNode node, String field) {
        String value = optionalText(node, field);
        if (value == null) {
            return List.of();
        }
        return java.util.Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(item -> !item.isEmpty())
                .distinct()
                .toList();
    }

    private void addUnique(List<String> values, String value) {
        String normalized = firstNonBlank(value);
        if (normalized != null && !values.contains(normalized)) {
            values.add(normalized);
        }
    }

    private String normalizeText(String value) {
        return value == null ? "" : value.trim().toLowerCase();
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private int optionalInt(JsonNode node, String field, int defaultValue, int min, int max) {
        String value = optionalText(node, field);
        if (value == null) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < min || parsed > max) {
                throw new IllegalArgumentException("MCP 参数超出范围：" + field + "，允许范围 " + min + "-" + max);
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("MCP 参数必须是数字：" + field, ex);
        }
    }

    private ObjectNode objectSchema(List<String> requiredFields, String... optionalFields) {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = objectMapper.createObjectNode();
        ArrayNode required = objectMapper.createArrayNode();
        for (String field : requiredFields) {
            ObjectNode property = objectMapper.createObjectNode();
            property.put("type", "string");
            properties.set(field, property);
            required.add(field);
        }
        for (String field : optionalFields) {
            ObjectNode property = objectMapper.createObjectNode();
            property.put("type", "string");
            properties.set(field, property);
        }
        schema.set("properties", properties);
        schema.set("required", required);
        return schema;
    }
}
