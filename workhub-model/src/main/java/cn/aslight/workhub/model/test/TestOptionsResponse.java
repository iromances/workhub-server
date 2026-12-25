package cn.aslight.workhub.model.test;

import java.util.List;

/**
 * 测试页面的下拉选项（REQ-e28a2785）：启用的业务线和启用的账号。
 * 测试角色没有权限调项目管理和系统管理里的同类接口，所以测试领域自己给一份。
 */
public record TestOptionsResponse(List<TestOptionsResponse.BusinessLineOption> businessLines,
                                  List<TestOptionsResponse.UserOption> users) {

    public record BusinessLineOption(String code, String name) {
    }

    public record UserOption(String userName, String displayName) {
    }

    public TestOptionsResponse {
        businessLines = businessLines == null ? List.of() : List.copyOf(businessLines);
        users = users == null ? List.of() : List.copyOf(users);
    }
}
