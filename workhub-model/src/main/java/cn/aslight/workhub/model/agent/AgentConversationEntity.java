package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/**
 * 数字员工会话（REQ-5e0a9e11）：一个会话对应 CLI 的一个原生会话；native_session_id 与 cli_type 在首个对话轮次结束后写入。
 * source（REQ-c051a911）：USER 人工对话、SCHEDULE 定时执行、INTAKE_DEV 需求 AI 开发、ISSUE_FIX 问题修复；
 * source_ref 记录系统来源的关联对象（需求 ID、工单 ID 列表），人工对话为 null。
 */
public record AgentConversationEntity(String id, String agentId, String title,
                                      String nativeSessionId, String cliType, long contextVersion,
                                      String createdBy, long version,
                                      LocalDateTime createdAt, LocalDateTime updatedAt,
                                      String source, String sourceRef) {
    public static final String USER = "USER";
    public static final String SCHEDULE = "SCHEDULE";
    public static final String INTAKE_DEV = "INTAKE_DEV";
    public static final String ISSUE_FIX = "ISSUE_FIX";

    public AgentConversationEntity(String id, String agentId, String title, String nativeSessionId, String cliType,
                                   long contextVersion, String createdBy, long version,
                                   LocalDateTime createdAt, LocalDateTime updatedAt) {
        this(id, agentId, title, nativeSessionId, cliType, contextVersion, createdBy, version, createdAt, updatedAt, USER, null);
    }

    public boolean isSystem() {
        return !USER.equals(source);
    }

    public static boolean isKnownSource(String source) {
        return USER.equals(source) || SCHEDULE.equals(source) || INTAKE_DEV.equals(source) || ISSUE_FIX.equals(source);
    }
}
