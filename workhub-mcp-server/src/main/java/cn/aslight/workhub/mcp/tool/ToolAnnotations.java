package cn.aslight.workhub.mcp.tool;

/**
 * MCP 工具注解。客户端把注解当提示而不是保证：readOnlyHint 为 true 的只读工具，多数客户端不再逐次确认。
 */
public record ToolAnnotations(boolean readOnlyHint,
                              boolean destructiveHint,
                              boolean idempotentHint,
                              boolean openWorldHint) {

    /** 只读工具，不改变任何外部状态。openWorld 为 true 表示会访问数据库、服务器、日志库（ELK 或华为云 LTS）、禅道、Jenkins 这类外部系统。 */
    public static ToolAnnotations readOnly(boolean openWorld) {
        return new ToolAnnotations(true, false, true, openWorld);
    }

    /** 只新增的工具，不覆盖也不删除已有内容。idempotent 表示同样的参数重复调用结果一致。 */
    public static ToolAnnotations additive(boolean idempotent, boolean openWorld) {
        return new ToolAnnotations(false, false, idempotent, openWorld);
    }

    /** 会覆盖、删除或改变现有状态的工具。对外发消息这类影响外部的操作也按这一类标注，让客户端保持确认。 */
    public static ToolAnnotations destructive(boolean idempotent, boolean openWorld) {
        return new ToolAnnotations(false, true, idempotent, openWorld);
    }
}
