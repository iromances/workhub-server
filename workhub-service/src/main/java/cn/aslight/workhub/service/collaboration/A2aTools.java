package cn.aslight.workhub.service.collaboration;

import java.util.Set;

/** REQ-79894896：数字员工发起 A2A 委派的五个内部工具。登记在平台 MCP 的「数字员工内部专用」分组。 */
public final class A2aTools {
    private A2aTools() {}

    public static final String DELEGATE = "delegate_a2a_task";
    public static final String LIST = "list_a2a_tasks";
    public static final String GET = "get_a2a_task";
    public static final String SUPPLY = "supply_a2a_input";
    public static final String CANCEL = "cancel_a2a_task";
    public static final Set<String> ALL = Set.of(DELEGATE, LIST, GET, SUPPLY, CANCEL);

    /** A2A 任务轮次与回报会话都不能发起委派。 */
    public static boolean delegates(String tool) { return DELEGATE.equals(tool); }
}
