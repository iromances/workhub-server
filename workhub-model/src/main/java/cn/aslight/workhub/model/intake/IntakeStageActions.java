package cn.aslight.workhub.model.intake;

import java.util.List;
import java.util.Map;

/**
 * 需求在当前阶段由谁处理、当前登录人能做什么（REQ-d4ba7da5）。只是给前端决定按钮亮或灰，后端执行时再校验一次。
 *
 * @param allowedActions 当前登录人在这条需求上能做的动作码；没有阶段操作权限的人恒为空
 * @param nextAction 当前阶段的下一步动作，没有则为空
 * @param handlerRole 下一步由谁处理：APPLICANT 需求提出人、DEV_OWNER 研发负责人、TEST_OWNER 测试负责人、ANY 任何有权限的人
 * @param handlerRoleName 处理人角色写给人看的文字
 * @param handlerUserNames 处理人账号；ANY 时为空
 * @param handlerDisplayNames 处理人显示名，与 handlerUserNames 一一对应
 * @param override 当前登录人有阶段代操作权限
 * @param actionHandlers 这一行的每个可做动作由谁处理（动作码 → 处理人），包括下一步、回退、暂停、恢复、关闭里当前阶段适用的那些；
 *                      前端给置灰的按钮写「当前由谁处理」时按动作取，比只看下一步准确
 */
public record IntakeStageActions(List<String> allowedActions,
                                 String nextAction,
                                 String handlerRole,
                                 String handlerRoleName,
                                 List<String> handlerUserNames,
                                 List<String> handlerDisplayNames,
                                 Boolean override,
                                 Map<String, ActionHandler> actionHandlers) {

    public IntakeStageActions {
        allowedActions = allowedActions == null ? List.of() : List.copyOf(allowedActions);
        handlerUserNames = handlerUserNames == null ? List.of() : List.copyOf(handlerUserNames);
        handlerDisplayNames = handlerDisplayNames == null ? List.of() : List.copyOf(handlerDisplayNames);
        actionHandlers = actionHandlers == null ? Map.of() : Map.copyOf(actionHandlers);
    }

    /** 某个动作的处理人。ANY 表示任何有权限的人，此时账号为空。 */
    public record ActionHandler(String role,
                                String roleName,
                                List<String> userNames,
                                List<String> displayNames) {
    }
}
