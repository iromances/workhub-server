package cn.aslight.workhub.service.agent;

/** 对外只返回固定原因，不把存储路径、请求正文和认证材料拼进消息。 */
public final class AgentMemoryException extends IllegalArgumentException {
    private final int status;
    private final String code;

    private AgentMemoryException(int status, String code, String reason) {
        super(code + " " + reason);
        this.status = status;
        this.code = code;
    }

    public int status() { return status; }
    public String code() { return code; }

    public static AgentMemoryException invalidScope() {
        return new AgentMemoryException(400, "INVALID_SCOPE", "需要单一、完整的业务线与环境");
    }

    static AgentMemoryException bad(String reason) {
        return new AgentMemoryException(400, "INVALID_ENTRY", reason);
    }

    static AgentMemoryException sensitive() {
        return new AgentMemoryException(400, "SENSITIVE_CONTENT", "请先移除敏感信息");
    }

    static AgentMemoryException denied() {
        return new AgentMemoryException(403, "SCOPE_DENIED", "没有本次记忆访问权限");
    }

    static AgentMemoryException missing() {
        return new AgentMemoryException(404, "MEMORY_NOT_FOUND", "找不到可用的记忆记录");
    }

    static AgentMemoryException conflict(String code) {
        return new AgentMemoryException(409, code, switch (code) {
            case "ACTIVE_RUN" -> "该数字员工有进行中的对话，请等待结束";
            case "MIGRATION_CONFLICT" -> "请先核对存储和迁移清单";
            case "REQUEST_CONFLICT" -> "同一请求键不能提交不同内容";
            default -> "记忆版本或状态已改变，请刷新后重试";
        });
    }

    static AgentMemoryException unavailable() {
        return new AgentMemoryException(503, "MEMORY_STORE_UNAVAILABLE", "无法核实记忆存储的一致性");
    }

    static AgentMemoryException isolation() {
        return new AgentMemoryException(503, "ISOLATION_UNAVAILABLE", "无法验证本轮 CLI 执行环境隔离，已阻止启动");
    }
}
