package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.mcp.McpCapabilityGroup;
import cn.aslight.workhub.model.mcp.McpPluginBundleResponse;
import cn.aslight.workhub.model.mcp.McpToolMetadata;
import cn.aslight.workhub.service.collaboration.A2aTools;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 统一 MCP 能力与工具元数据目录（WorkHub 自身能力与公司集成能力合并治理）。
 */
@Component
public class McpCapabilityCatalog {

    public static final String APPROVAL_RESULT_TOOL = "get_mcp_approval_result";
    public static final String INTAKE_ATTACHMENT_TOOL = "get_intake_attachment";
    public static final String INTAKE_ATTACHMENT_DOWNLOAD_TOOL = "download_intake_attachment";
    public static final String TROUBLESHOOTING_CONTEXT_TOOL = "get_troubleshooting_context";
    public static final String BUSINESS_SCHEMA_TOOL = "describe_business_schema";
    public static final String K8S_WORKLOAD_STATUS_TOOL = "get_k8s_workload_status";
    public static final String K8S_EVENTS_TOOL = "list_k8s_events";
    public static final String K8S_POD_LOGS_TOOL = "read_k8s_pod_logs";

    static boolean isIntakeAttachmentTool(String name) {
        return INTAKE_ATTACHMENT_TOOL.equals(name) || INTAKE_ATTACHMENT_DOWNLOAD_TOOL.equals(name);
    }

    static boolean isRepositoryRead(String name) {
        return "list_repository_files".equals(name) || "read_repository_text_file".equals(name)
                || "search_repository_text".equals(name);
    }

    private final Map<String, McpToolMetadata> tools;

    public McpCapabilityCatalog() {
        Map<String, McpToolMetadata> map = new LinkedHashMap<>();
        // 基础元信息与指引
        register(map, "list_mcp_targets", McpCapabilityGroup.DISCOVERY, "发现目标与业务线目录", false, false, "LOW");
        register(map, "get_business_line_context", McpCapabilityGroup.DISCOVERY, "获取业务线上下文", false, false, "LOW");
        register(map, "get_knowledge_context", McpCapabilityGroup.DISCOVERY, "获取知识库路径上下文", false, false, "LOW");
        register(map, TROUBLESHOOTING_CONTEXT_TOOL, McpCapabilityGroup.DISCOVERY, "获取业务线排查上下文", false, false, "LOW");
        register(map, "read_workhub_guide", McpCapabilityGroup.DISCOVERY, "读取 WorkHub 规范指引", false, false, "LOW");
        register(map, APPROVAL_RESULT_TOOL, McpCapabilityGroup.DISCOVERY, "查询人工二次授权结果", false, false, "LOW");

        // 工作台文档
        register(map, "list_workhub_documents", McpCapabilityGroup.WORKHUB_DOCS, "列出工作台归档文档", false, false, "LOW");
        register(map, "read_workhub_document", McpCapabilityGroup.WORKHUB_DOCS, "读取工作台归档文档", false, false, "LOW");

        // 数据库只读
        register(map, "run_readonly_query", McpCapabilityGroup.DATABASE_READ, "执行受控只读 SQL 查询", false, false, "MEDIUM");
        register(map, BUSINESS_SCHEMA_TOOL, McpCapabilityGroup.DATABASE_READ, "查询业务库表结构", false, false, "LOW");

        // 服务器运维只读
        register(map, "get_service_status", McpCapabilityGroup.SERVER_OPS_READ, "查询服务状态", false, false, "LOW");
        register(map, "read_service_logs", McpCapabilityGroup.SERVER_OPS_READ, "尾读服务或日志文件内容", false, false, "MEDIUM");
        register(map, "search_service_logs", McpCapabilityGroup.SERVER_OPS_READ, "检索服务器日志文件", false, false, "MEDIUM");
        register(map, "list_server_directory", McpCapabilityGroup.SERVER_OPS_READ, "浏览服务器白名单目录", false, false, "MEDIUM");
        register(map, "read_server_file", McpCapabilityGroup.SERVER_OPS_READ, "读取服务器白名单文本文件", false, false, "MEDIUM");

        // 业务日志（ELK 或华为云 LTS，按范围的来源选择）
        register(map, "search_business_logs", McpCapabilityGroup.BUSINESS_LOGS_READ, "实时检索业务日志（ELK 或华为云 LTS）", false, false, "MEDIUM");

        // 代码仓库只读
        register(map, "list_repository_files", McpCapabilityGroup.GIT_REPO_READ, "浏览代码仓库文件列表", false, false, "LOW");
        register(map, "read_repository_text_file", McpCapabilityGroup.GIT_REPO_READ, "读取代码仓库文本文件", false, false, "LOW");
        register(map, "search_repository_text", McpCapabilityGroup.GIT_REPO_READ, "检索代码仓库文本关键字", false, false, "LOW");

        // 需求管理只读
        register(map, "get_intake_detail", McpCapabilityGroup.INTAKE_READ, "查询需求详情", false, false, "LOW");
        register(map, INTAKE_ATTACHMENT_TOOL, McpCapabilityGroup.INTAKE_READ, "读取需求附件文本与 ZIP 目录", false, false, "LOW");
        register(map, INTAKE_ATTACHMENT_DOWNLOAD_TOOL, McpCapabilityGroup.INTAKE_ATTACHMENT_DOWNLOAD, "下载需求附件或 ZIP 成员原件", false, false, "HIGH");
        register(map, "search_intakes", McpCapabilityGroup.INTAKE_READ, "检索需求清单", false, false, "LOW");
        register(map, "get_requirement_test_context", McpCapabilityGroup.INTAKE_READ, "获取需求测试上下文", false, false, "LOW");
        register(map, "get_business_line_test_context", McpCapabilityGroup.INTAKE_READ, "获取业务线测试上下文", false, false, "LOW");

        // 禅道只读
        register(map, "search_zentao_bugs", McpCapabilityGroup.ZENTAO_READ, "检索禅道缺陷", false, false, "LOW");
        register(map, "get_zentao_bug", McpCapabilityGroup.ZENTAO_READ, "查询禅道缺陷详情", false, false, "LOW");
        register(map, "get_zentao_story", McpCapabilityGroup.ZENTAO_READ, "查询禅道需求详情", false, false, "LOW");
        register(map, "get_zentao_task", McpCapabilityGroup.ZENTAO_READ, "查询禅道任务详情", false, false, "LOW");
        register(map, "get_zentao_execution", McpCapabilityGroup.ZENTAO_READ, "查询禅道迭代详情", false, false, "LOW");

        // Jenkins 只读
        register(map, "list_jenkins_jobs", McpCapabilityGroup.JENKINS_READ, "列出 Jenkins 任务", false, false, "LOW");
        register(map, "get_jenkins_job", McpCapabilityGroup.JENKINS_READ, "查询 Jenkins 任务详情", false, false, "LOW");
        register(map, "get_jenkins_build", McpCapabilityGroup.JENKINS_READ, "查询 Jenkins 构建详情", false, false, "LOW");
        register(map, "get_jenkins_build_log", McpCapabilityGroup.JENKINS_READ, "尾读 Jenkins 控制台日志", false, false, "LOW");

        // K8s 只读：只访问目标里登记过的 Deployment，令牌不出服务端（REQ-78c9b901）
        register(map, K8S_WORKLOAD_STATUS_TOOL, McpCapabilityGroup.K8S_READ, "查看 K8s 工作负载状态与 Pod 概况", false, false, "LOW");
        register(map, K8S_EVENTS_TOOL, McpCapabilityGroup.K8S_READ, "查看 K8s 工作负载及其 Pod 的事件", false, false, "MEDIUM");
        register(map, K8S_POD_LOGS_TOOL, McpCapabilityGroup.K8S_READ, "尾读 K8s Pod 日志并脱敏", false, false, "MEDIUM");

        // 写操作与外部动作（默认对外部关闭）
        register(map, "sync_gitlab_group_repositories", McpCapabilityGroup.WRITE_AND_EXTERNAL, "同步 GitLab 业务线代码仓库", true, false, "HIGH");
        register(map, "send_wecom_robot_markdown", McpCapabilityGroup.WRITE_AND_EXTERNAL, "发送企业微信群机器人消息", true, false, "HIGH");
        register(map, "create_issue", McpCapabilityGroup.WRITE_AND_EXTERNAL, "创建迭代工单", true, false, "HIGH");
        register(map, "submit_deliverable", McpCapabilityGroup.WRITE_AND_EXTERNAL, "提交交付物", true, false, "HIGH");

        // 数字员工内部专用（永不对外部 AI 暴露）
        register(map, "report_chat_progress", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "报告本轮公开进展", true, true, "LOW");
        register(map, "update_schedule", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "调整数字员工定时计划", true, true, "HIGH");
        register(map, "list_issues", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "列出迭代工单", false, true, "LOW");
        register(map, "repository_blame", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "查询仓库文件提交归属", false, true, "LOW");
        cn.aslight.workhub.service.collaboration.CollaborationTools.PERMISSION.forEach((name,action)->
                register(map,name,McpCapabilityGroup.INTERNAL_AGENT_ONLY,"受控协作 "+action,
                        cn.aslight.workhub.service.collaboration.CollaborationTools.writes(name),true,"HIGH"));
        register(map, "submit_report", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "提交数字员工报告", true, true, "HIGH");
        // REQ-e28a2785：测试轮次自动执行里回写用例结果的工具，只对员工自己的运行开放
        register(map, "report_test_case_results", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "回写测试用例执行结果", true, true, "HIGH");
        register(map, "run_business_monitor", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "触发数字员工业务监测", true, true, "HIGH");
        register(map, "submit_delivery", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "提交数字员工交付验证", true, true, "HIGH");
        register(map, "memory_save", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "保存数字员工记忆", true, true, "HIGH");
        register(map, "memory_delete", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "删除数字员工记忆", true, true, "HIGH");
        // REQ-f28567e3：平台任务轮次里把需要归属人本人处理的问题转达给他。只对平台任务轮次开放，同样不对外部开放。
        register(map, cn.aslight.workhub.service.im.ImTurnToolPolicy.NOTIFY_OWNER_TOOL, McpCapabilityGroup.INTERNAL_AGENT_ONLY,
                "转达问题给数字员工归属人", true, true, "HIGH");
        // REQ-2f35ccc2：组织关系。只说明责任分工，沿关系派发与汇报会消耗对方的模型调用，同样不对外部开放。
        register(map, "get_agent_organization", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "读取数字员工组织关系", false, true, "LOW");
        register(map, "list_subordinate_reports", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "读取直接下属的正式报告投影", false, true, "LOW");
        register(map, "list_org_tasks", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "列出数字员工的组织任务", false, true, "LOW");
        register(map, "assign_subordinate_task", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "向直接下属派发任务", true, true, "HIGH");
        register(map, "report_to_superior", McpCapabilityGroup.INTERNAL_AGENT_ONLY, "向直接上级汇报", true, true, "HIGH");
        // REQ-79894896：数字员工发起 A2A 委派。内容会离开 WorkHub，同样不对外部开放；查询只读。
        register(map, A2aTools.DELEGATE, McpCapabilityGroup.INTERNAL_AGENT_ONLY, "向外部对端发起 A2A 委派", true, true, "HIGH");
        register(map, A2aTools.LIST, McpCapabilityGroup.INTERNAL_AGENT_ONLY, "列出数字员工发起的 A2A 委派", false, true, "LOW");
        register(map, A2aTools.GET, McpCapabilityGroup.INTERNAL_AGENT_ONLY, "读取数字员工发起的 A2A 委派", false, true, "LOW");
        register(map, A2aTools.SUPPLY, McpCapabilityGroup.INTERNAL_AGENT_ONLY, "向外部对端补交 A2A 委派的输入", true, true, "HIGH");
        register(map, A2aTools.CANCEL, McpCapabilityGroup.INTERNAL_AGENT_ONLY, "取消数字员工发起的 A2A 委派", true, true, "HIGH");

        this.tools = Collections.unmodifiableMap(map);
    }

    private static void register(Map<String, McpToolMetadata> map,
                                 String toolName,
                                 McpCapabilityGroup group,
                                 String displayName,
                                 boolean writeOperation,
                                 boolean internalAgentOnly,
                                 String defaultRiskLevel) {
        map.put(toolName, new McpToolMetadata(toolName, group, displayName, writeOperation, internalAgentOnly, defaultRiskLevel));
    }

    public Collection<McpToolMetadata> allTools() {
        return tools.values();
    }

    public Optional<McpToolMetadata> find(String toolName) {
        if (toolName == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(tools.get(toolName));
    }

    public McpToolMetadata resolveOrDefault(String toolName) {
        return find(toolName).orElse(new McpToolMetadata(
                toolName,
                McpCapabilityGroup.WRITE_AND_EXTERNAL,
                toolName,
                true,
                false,
                "HIGH"
        ));
    }

    public boolean isWriteTool(String toolName) {
        return resolveOrDefault(toolName).writeOperation();
    }

    public boolean isInternalOnly(String toolName) {
        return resolveOrDefault(toolName).internalAgentOnly();
    }

    public Set<String> externalReadOnlyToolNames() {
        Set<String> result = new LinkedHashSet<>();
        for (McpToolMetadata meta : tools.values()) {
            if (!meta.writeOperation() && !meta.internalAgentOnly()) {
                result.add(meta.toolName());
            }
        }
        return result;
    }

    public Set<String> toolsInGroups(Collection<String> groupCodes) {
        if (groupCodes == null || groupCodes.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String code : groupCodes) {
            if (code != null && !code.isBlank()) {
                normalized.add(code.trim().toUpperCase());
            }
        }
        Set<String> result = new LinkedHashSet<>();
        for (McpToolMetadata meta : tools.values()) {
            if (normalized.contains(meta.capabilityGroup().name())) {
                result.add(meta.toolName());
            }
        }
        return result;
    }

    public List<McpPluginBundleResponse.CapabilityGroupSummary> groupSummaries() {
        Map<McpCapabilityGroup, List<McpToolMetadata>> grouped = new LinkedHashMap<>();
        for (McpCapabilityGroup group : McpCapabilityGroup.values()) {
            grouped.put(group, new ArrayList<>());
        }
        for (McpToolMetadata meta : tools.values()) {
            grouped.computeIfAbsent(meta.capabilityGroup(), ignored -> new ArrayList<>()).add(meta);
        }
        List<McpPluginBundleResponse.CapabilityGroupSummary> summaries = new ArrayList<>();
        for (Map.Entry<McpCapabilityGroup, List<McpToolMetadata>> entry : grouped.entrySet()) {
            McpCapabilityGroup group = entry.getKey();
            summaries.add(new McpPluginBundleResponse.CapabilityGroupSummary(
                    group.name(),
                    group.getDisplayName(),
                    group.getDescription(),
                    group.isWriteGroup(),
                    group.isInternalAgentOnly(),
                    List.copyOf(entry.getValue())
            ));
        }
        return summaries;
    }
}
