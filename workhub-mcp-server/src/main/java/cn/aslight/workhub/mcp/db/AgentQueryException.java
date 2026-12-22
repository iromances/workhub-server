package cn.aslight.workhub.mcp.db;

/** 对外只提供固定提示，绝不传播包含 SQL、连接或单元格内容的嵌套异常。 */
public final class AgentQueryException extends RuntimeException {
    public enum Reason {
        AGENT_ACCESS_DENIED("员工轮次或目标授权已失效"),
        MASKED_SOURCE_REQUIRED("受限数据源不可用，已停止查询"),
        QUERY_NOT_ALLOWED("查询不符合目标的只读规则，请先查看可用字段和查询范围"),
        QUERY_FAILED("数据库查询失败"),
        MASKING_FAILED("无法安全返回查询结果");

        private final String message;

        Reason(String message) {
            this.message = message;
        }
    }

    private final Reason reason;

    public AgentQueryException(Reason reason) {
        super(reason.name() + " " + reason.message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
