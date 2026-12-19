package cn.aslight.workhub.model.ops;

import java.util.List;

/** 值班与责任表、通报策略表单的下拉选项（REQ-8537152e）：启用的业务线及其环境、平台活跃用户、默认静默小时数。 */
public record PatrolConfigOptions(List<BusinessLineOption> businessLines, List<UserOption> users, int defaultSuppressHours) {

    public record BusinessLineOption(String code, String name, List<String> environments) {
    }

    public record UserOption(String userName, String displayName) {
    }
}
