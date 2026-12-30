package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/**
 * 数字员工会话（REQ-5e0a9e11）：一个会话对应 CLI 的一个原生会话；native_session_id 与 cli_type 在首个对话轮次结束后写入。
 * source（REQ-c051a911）：USER 人工对话、SCHEDULE 定时执行、INTAKE_DEV 需求 AI 开发、ISSUE_FIX 问题修复；
 * REQ-2f35ccc2 增加 ORG_TASK 上级派发、ORG_REPORT 下属汇报。
 * source_ref 记录系统来源的关联对象（需求 ID、工单 ID 列表、组织任务 ID），人工对话为 null。
 * model 与 reasoningLevel（REQ-a94537c5）：仅 CLI 接入的会话级覆盖值，空则沿用员工/AI 接入默认值。
 */
public record AgentConversationEntity(String id, String agentId, String title,
                                      String nativeSessionId, String cliType, long contextVersion,
                                      String createdBy, long version,
                                      LocalDateTime createdAt, LocalDateTime updatedAt,
                                      String source, String sourceRef,
                                      String model, String reasoningLevel) {
    public static final String COLLAB = "COLLAB";
    public static final String USER = "USER";
    public static final String SCHEDULE = "SCHEDULE";
    public static final String INTAKE_DEV = "INTAKE_DEV";
    public static final String ISSUE_FIX = "ISSUE_FIX";
    public static final String TICKET_DEV = "TICKET_DEV";
    public static final String TICKET_ACCEPT = "TICKET_ACCEPT";
    public static final String TICKET_VERIFY = "TICKET_VERIFY";
    /** REQ-2f35ccc2：上级派发给下属的任务会话、下属向上级的汇报会话，来源引用是组织任务标识。 */
    public static final String ORG_TASK = "ORG_TASK";
    public static final String ORG_REPORT = "ORG_REPORT";
    /**
     * REQ-8537152e：信号核实的值班会话，来源引用形如 SIGNAL:业务线:环境:班次:代次，同一班次的批次续接同一会话；
     * TICKET_RECHECK 是工单进入待上线或已上线后的复查会话，来源引用是工单标识。
     */
    public static final String SIGNAL = "SIGNAL";
    public static final String TICKET_RECHECK = "TICKET_RECHECK";
    /**
     * REQ-f28567e3：会话里 @ 数字分身发起的任务会话，来源引用是平台任务号，每个任务各开一个会话；
     * 发起人是 @ 的人，不是员工归属人，按任务记录准入。
     */
    public static final String AGENT_TASK = "AGENT_TASK";
    /**
     * REQ-e28a2785：测试轮次的自动执行会话，来源引用是轮次编号；员工在这一轮里执行用例并通过
     * report_test_case_results 回写结果，发起人是点「启动」的人。
     */
    public static final String TEST_EXECUTE = "TEST_EXECUTE";
    /**
     * REQ-79894896：外部系统经 A2A 入口交给员工的任务会话（来源引用是入站任务标识，重试一轮在标识后加「:1」），
     * 以及外部对端结束后的回报会话（来源引用是委派标识）。两种会话都不读写业务记忆，回报会话不能再发起委派。
     */
    public static final String A2A_TASK = "A2A_TASK";
    public static final String A2A_REPORT = "A2A_REPORT";

    /** 组织任务的会话：首条轮次按组织关系准入，不要求发起人是本员工的归属人。 */
    public static boolean orgSource(String source) { return ORG_TASK.equals(source) || ORG_REPORT.equals(source); }

    public AgentConversationEntity(String id, String agentId, String title, String nativeSessionId, String cliType,
                                   long contextVersion, String createdBy, long version,
                                   LocalDateTime createdAt, LocalDateTime updatedAt) {
        this(id, agentId, title, nativeSessionId, cliType, contextVersion, createdBy, version, createdAt, updatedAt, USER, null, null, null);
    }

    public AgentConversationEntity(String id, String agentId, String title, String nativeSessionId, String cliType,
                                   long contextVersion, String createdBy, long version,
                                   LocalDateTime createdAt, LocalDateTime updatedAt,
                                   String source, String sourceRef) {
        this(id, agentId, title, nativeSessionId, cliType, contextVersion, createdBy, version, createdAt, updatedAt, source, sourceRef, null, null);
    }

    public boolean isSystem() {
        return !USER.equals(source);
    }

    public static boolean isKnownSource(String source) {
        return COLLAB.equals(source) || USER.equals(source) || SCHEDULE.equals(source) || INTAKE_DEV.equals(source)
                || ISSUE_FIX.equals(source) || TICKET_DEV.equals(source)
                || TICKET_ACCEPT.equals(source) || TICKET_VERIFY.equals(source) || orgSource(source)
                || SIGNAL.equals(source) || TICKET_RECHECK.equals(source)
                || AGENT_TASK.equals(source) || TEST_EXECUTE.equals(source)
                || A2A_TASK.equals(source) || A2A_REPORT.equals(source);
    }
}
