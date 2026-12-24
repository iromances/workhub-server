package cn.aslight.workhub.model.im;

import java.util.List;

/**
 * 可用员工清单的返回（REQ-f28567e3，Design 3.2）：GET /api/im/integration/employees?imUserId=&email=。
 * user 是这位 IM 用户对应到的 WorkHub 账号；employees 是他名下的全部数字员工，加上「开放到 IM」且启用的公共数字员工。
 */
public record ImEmployeesResponse(ImUserView user, List<ImEmployeeView> employees) {

    /** IM 用户对应到的 WorkHub 账号。 */
    public record ImUserView(String username, String displayName) {
    }
}
