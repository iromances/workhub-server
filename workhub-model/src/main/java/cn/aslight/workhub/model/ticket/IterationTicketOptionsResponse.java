package cn.aslight.workhub.model.ticket;

import java.util.List;

/** 迭代工单页下拉选项：业务线（含支持环境）、所属系统、用户、可用数字员工、已配置 Jenkins 测试构建绑定。 */
public record IterationTicketOptionsResponse(
        List<BusinessLineOption> businessLines,
        List<UserOption> users,
        List<AgentOption> agents,
        List<JenkinsBindingOption> jenkinsBindings,
        List<SystemOption> systems) {

    public record BusinessLineOption(String code, String name, List<String> environments, List<String> p3Environments) {
        public BusinessLineOption(String code, String name, List<String> environments) {
            this(code, name, environments, List.of());
        }
    }
    public record UserOption(String userName, String displayName) { }
    public record AgentOption(String id, String name, List<String> businessLineCodes) { }
    public record JenkinsBindingOption(String id, String name, String businessLineCode,
                                       String environmentCode, String systemName, String jobName) { }
    /** 启用的涉及系统：业务线系统带所属业务线，中台系统（MIDDLE_PLATFORM）的 businessLineCode 为空串。 */
    public record SystemOption(String systemName, String systemScope, String businessLineCode, String businessLineName) { }
}
