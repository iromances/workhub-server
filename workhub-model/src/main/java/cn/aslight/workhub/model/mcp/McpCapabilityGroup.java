package cn.aslight.workhub.model.mcp;

/**
 * 统一 MCP 能力分组（WorkHub 自身能力与公司集成能力共享同一套角色授权维度）。
 */
public enum McpCapabilityGroup {

    DISCOVERY("基础元信息与指引", "目标目录、业务线上下文、知识库路径、平台规范与二次授权结果回查", false, false),
    WORKHUB_DOCS("工作台文档", "查询与读取 WorkHub 平台登记文档", false, false),
    DATABASE_READ("数据库只读", "受控只读 SQL 查询与结果脱敏", false, false),
    SERVER_OPS_READ("服务器运维只读", "服务状态、受控日志读取检索与白名单目录/文件读取", false, false),
    BUSINESS_LOGS_READ("业务日志", "受控业务日志实时检索（来源为 ELK 或华为云 LTS，按范围配置）", false, false),
    GIT_REPO_READ("代码仓库只读", "读取与检索工作区代码仓库文件", false, false),
    INTAKE_READ("需求管理只读", "检索需求、读取需求详情、附件文本、ZIP 目录及测试上下文", false, false),
    INTAKE_ATTACHMENT_DOWNLOAD("需求附件原件下载", "按块获取需求附件或 ZIP 成员的原始字节，需单独授权", false, false),
    ZENTAO_READ("禅道只读", "查询禅道缺陷、需求、任务与迭代", false, false),
    JENKINS_READ("Jenkins 只读", "查看 Jenkins 任务、构建详情与控制台日志", false, false),
    K8S_READ("K8s 只读", "查看已登记工作负载的状态、事件与 Pod 日志（只读，不执行任何操作）", false, false),
    WRITE_AND_EXTERNAL("写操作与外部动作", "代码同步、外发企微群消息、创建缺陷、提交交付物（默认对外部关闭）", true, false),
    INTERNAL_AGENT_ONLY("数字员工内部专用", "数字员工对话托管工具（记忆、日程、报告、监测），永不对外部 AI 开放", true, true);

    private final String displayName;
    private final String description;
    private final boolean writeGroup;
    private final boolean internalAgentOnly;

    McpCapabilityGroup(String displayName, String description, boolean writeGroup, boolean internalAgentOnly) {
        this.displayName = displayName;
        this.description = description;
        this.writeGroup = writeGroup;
        this.internalAgentOnly = internalAgentOnly;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getDescription() {
        return description;
    }

    public boolean isWriteGroup() {
        return writeGroup;
    }

    public boolean isInternalAgentOnly() {
        return internalAgentOnly;
    }
}
