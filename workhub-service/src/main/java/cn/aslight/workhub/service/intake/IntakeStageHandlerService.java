package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeFlowMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStageActions;
import cn.aslight.workhub.model.intake.IntakeStageHandlerEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 需求阶段的处理人（REQ-d4ba7da5，Design 3.7）。
 *
 * <p>每个阶段动作对应一个处理人角色，配置在 pm_intake_stage_handler 里，按需求类型分开，管理员可改。
 * 用户触发的推进、回退、暂停、恢复先过 {@link #check}；系统自动的流转（AI 自测通过、异步识别）不经过这里。</p>
 *
 * <p>取不到处理人时逐级退回：测试负责人、提出人取不到退回研发负责人，研发负责人也没有退回「任何有权限的人」。</p>
 */
@Service
public class IntakeStageHandlerService {

    private static final Logger log = LoggerFactory.getLogger(IntakeStageHandlerService.class);

    /** 系统配置里的开关。 */
    public static final String CONFIG_GROUP = "intake.stageHandler";
    public static final String CONFIG_KEY_ENFORCE = "enforce";
    public static final String PERMISSION_OPERATE = "intake:stage:operate";
    public static final String PERMISSION_OVERRIDE = "intake:stage:override";
    /** 暂停、恢复不是阶段推进动作，配置里单列两个动作码。 */
    public static final String ACTION_PAUSE = "PAUSE";
    public static final String ACTION_RESUME = "RESUME";

    static final String OPERATIONS_TYPE = "数据提取/运维";

    /** 该类型的全部阶段动作；配置页要求逐个指定处理人，与迁移里的默认行一致。 */
    static final List<String> DEVELOPMENT_ACTIONS = List.of(
            IntakeDemandStatusRules.ACTION_START_CLARIFICATION,
            IntakeDemandStatusRules.ACTION_CONFIRM_CLARIFICATION,
            IntakeDemandStatusRules.ACTION_COMPLETE_EVALUATION,
            IntakeDemandStatusRules.ACTION_CONFIRM_SCHEDULING,
            IntakeDemandStatusRules.ACTION_CONFIRM_DESIGN,
            IntakeDemandStatusRules.ACTION_SUBMIT_TESTING,
            IntakeDemandStatusRules.ACTION_PASS_TESTING,
            IntakeDemandStatusRules.ACTION_CONFIRM_ACCEPTANCE,
            IntakeDemandStatusRules.ACTION_CONFIRM_RELEASE,
            IntakeDemandStatusRules.ACTION_CLOSE_REQUIREMENT,
            IntakeDemandStatusRules.ACTION_ROLLBACK_STAGE,
            ACTION_PAUSE,
            ACTION_RESUME);
    static final List<String> OPERATIONS_ACTIONS = List.of(
            IntakeDemandStatusRules.ACTION_CONFIRM_RECORDED,
            IntakeDemandStatusRules.ACTION_START_CLARIFICATION,
            IntakeDemandStatusRules.ACTION_CONFIRM_CLARIFICATION,
            IntakeDemandStatusRules.ACTION_START_PROCESSING,
            IntakeDemandStatusRules.ACTION_SUBMIT_ACCEPTANCE,
            IntakeDemandStatusRules.ACTION_CONFIRM_ACCEPTANCE,
            IntakeDemandStatusRules.ACTION_CLOSE_REQUIREMENT,
            IntakeDemandStatusRules.ACTION_ROLLBACK_STAGE,
            ACTION_PAUSE,
            ACTION_RESUME);

    private static final Map<String, String> ACTION_NAMES = Map.ofEntries(
            Map.entry(IntakeDemandStatusRules.ACTION_START_CLARIFICATION, "开始澄清"),
            Map.entry(IntakeDemandStatusRules.ACTION_CONFIRM_RECORDED, "确认收录"),
            Map.entry(IntakeDemandStatusRules.ACTION_CONFIRM_CLARIFICATION, "澄清完成"),
            Map.entry(IntakeDemandStatusRules.ACTION_START_PROCESSING, "开始处理"),
            Map.entry(IntakeDemandStatusRules.ACTION_SUBMIT_ACCEPTANCE, "提交验收"),
            Map.entry(IntakeDemandStatusRules.ACTION_COMPLETE_EVALUATION, "评估完成"),
            Map.entry(IntakeDemandStatusRules.ACTION_CONFIRM_SCHEDULING, "排期确认"),
            Map.entry(IntakeDemandStatusRules.ACTION_CONFIRM_DESIGN, "设计完成"),
            Map.entry(IntakeDemandStatusRules.ACTION_SUBMIT_TESTING, "提交测试"),
            Map.entry(IntakeDemandStatusRules.ACTION_PASS_TESTING, "测试通过"),
            Map.entry(IntakeDemandStatusRules.ACTION_CONFIRM_RELEASE, "确认上线"),
            Map.entry(IntakeDemandStatusRules.ACTION_CONFIRM_ACCEPTANCE, "验收通过"),
            Map.entry(IntakeDemandStatusRules.ACTION_CLOSE_REQUIREMENT, "关闭需求"),
            Map.entry(IntakeDemandStatusRules.ACTION_ROLLBACK_STAGE, "回退"),
            Map.entry(ACTION_PAUSE, "暂停"),
            Map.entry(ACTION_RESUME, "恢复"));

    private static final Map<String, String> ROLE_NAMES = Map.of(
            IntakeStageHandlerEntity.ROLE_APPLICANT, "需求提出人",
            IntakeStageHandlerEntity.ROLE_DEV_OWNER, "研发负责人",
            IntakeStageHandlerEntity.ROLE_TEST_OWNER, "测试负责人",
            IntakeStageHandlerEntity.ROLE_ANY, "任何有权限的人");

    /** 每个阶段能往前走的动作。已暂停、终态不在表里；运维的「已收录」有确认收录和开始澄清两条路。 */
    private static final Map<String, List<String>> DEVELOPMENT_FORWARD = Map.ofEntries(
            Map.entry(IntakeDemandStatusRules.RECORDED, List.of(IntakeDemandStatusRules.ACTION_START_CLARIFICATION)),
            Map.entry(IntakeDemandStatusRules.CLARIFYING, List.of(IntakeDemandStatusRules.ACTION_CONFIRM_CLARIFICATION)),
            Map.entry(IntakeDemandStatusRules.PENDING_EVALUATION, List.of(IntakeDemandStatusRules.ACTION_COMPLETE_EVALUATION)),
            Map.entry(IntakeDemandStatusRules.PENDING_SCHEDULING, List.of(IntakeDemandStatusRules.ACTION_CONFIRM_SCHEDULING)),
            Map.entry(IntakeDemandStatusRules.PENDING_DESIGN, List.of(IntakeDemandStatusRules.ACTION_CONFIRM_DESIGN)),
            Map.entry(IntakeDemandStatusRules.IN_DEVELOPMENT, List.of(IntakeDemandStatusRules.ACTION_SUBMIT_TESTING)),
            Map.entry(IntakeDemandStatusRules.DEVELOPMENT_COMPLETED, List.of(IntakeDemandStatusRules.ACTION_SUBMIT_TESTING)),
            Map.entry(IntakeDemandStatusRules.TESTING, List.of(IntakeDemandStatusRules.ACTION_PASS_TESTING)),
            Map.entry(IntakeDemandStatusRules.PENDING_ACCEPTANCE, List.of(IntakeDemandStatusRules.ACTION_CONFIRM_ACCEPTANCE)),
            Map.entry(IntakeDemandStatusRules.PENDING_RELEASE, List.of(IntakeDemandStatusRules.ACTION_CONFIRM_RELEASE)));
    private static final Map<String, List<String>> OPERATIONS_FORWARD = Map.ofEntries(
            Map.entry(IntakeDemandStatusRules.RECORDED, List.of(IntakeDemandStatusRules.ACTION_CONFIRM_RECORDED,
                    IntakeDemandStatusRules.ACTION_START_CLARIFICATION)),
            Map.entry(IntakeDemandStatusRules.CLARIFYING, List.of(IntakeDemandStatusRules.ACTION_CONFIRM_CLARIFICATION)),
            Map.entry(IntakeDemandStatusRules.PENDING_PROCESSING, List.of(IntakeDemandStatusRules.ACTION_START_PROCESSING)),
            Map.entry(IntakeDemandStatusRules.PROCESSING, List.of(IntakeDemandStatusRules.ACTION_SUBMIT_ACCEPTANCE)),
            Map.entry(IntakeDemandStatusRules.PENDING_ACCEPTANCE, List.of(IntakeDemandStatusRules.ACTION_CONFIRM_ACCEPTANCE)));

    private static final int TITLE_NAME_LIMIT = 100;

    private final IntakeFlowMapper flowMapper;
    private final UserMapper userMapper;
    private final PermissionContextService permissions;
    private final NotificationService notificationService;
    private final SysConfigService sysConfigService;

    public IntakeStageHandlerService(IntakeFlowMapper flowMapper,
                                     UserMapper userMapper,
                                     PermissionContextService permissions,
                                     NotificationService notificationService,
                                     SysConfigService sysConfigService) {
        this.flowMapper = flowMapper;
        this.userMapper = userMapper;
        this.permissions = permissions;
        this.notificationService = notificationService;
        this.sysConfigService = sysConfigService;
    }

    /** 操作人自己的权限：能不能推进阶段、能不能代操作。 */
    public record Operator(String userName, boolean canOperate, boolean canOverride) {
    }

    /**
     * 某个动作的处理人。restricted 为 false 表示任何有阶段操作权限的人都能做。
     * displayNames 与 userNames 一一对应，账号已停用或查不到显示名时用账号本身。
     */
    public record Handlers(String role, List<String> userNames, List<String> displayNames) {
        static final Handlers ANY = new Handlers(IntakeStageHandlerEntity.ROLE_ANY, List.of(), List.of());

        boolean restricted() {
            return !IntakeStageHandlerEntity.ROLE_ANY.equals(role);
        }

        /** 「研发负责人（石浩、王文龙）」 */
        String text() {
            return ROLE_NAMES.getOrDefault(role, role) + "（" + String.join("、", displayNames) + "）";
        }
    }

    /** 是否启用处理人校验。配置读不到或写错时按启用处理。 */
    public boolean enforced() {
        if (sysConfigService == null) {
            return true;
        }
        try {
            String value = sysConfigService.findPlainValue(CONFIG_GROUP, CONFIG_KEY_ENFORCE);
            return !"false".equalsIgnoreCase(trimToNull(value));
        } catch (RuntimeException ex) {
            return true;
        }
    }

    /** 该需求类型的全部阶段动作，配置页用。 */
    public static List<String> actionsOf(String requirementType) {
        return OPERATIONS_TYPE.equals(trimToNull(requirementType)) ? OPERATIONS_ACTIONS : DEVELOPMENT_ACTIONS;
    }

    public static String actionName(String action) {
        return ACTION_NAMES.getOrDefault(action, action);
    }

    public static String roleName(String role) {
        return ROLE_NAMES.getOrDefault(role, role);
    }

    /** 当前阶段能往前走的动作；已暂停、终态、还没进入业务阶段时为空。 */
    public static List<String> forwardActions(String requirementType, String demandStatus) {
        if (demandStatus == null) {
            return List.of();
        }
        Map<String, List<String>> table = OPERATIONS_TYPE.equals(trimToNull(requirementType))
                ? OPERATIONS_FORWARD : DEVELOPMENT_FORWARD;
        return table.getOrDefault(demandStatus, List.of());
    }

    public Operator operator(String userName) {
        String name = trimToNull(userName);
        if (name == null) {
            return new Operator(null, false, false);
        }
        SysUserEntity user;
        try {
            user = permissions.requireActiveUser(name);
        } catch (IllegalArgumentException ex) {
            // 账号不存在或已停用：没有任何阶段权限。
            return new Operator(name, false, false);
        }
        if (user == null || permissions == null) {
            return new Operator(name, false, false);
        }
        List<String> codes = permissions.permissionCodes(user.getId());
        return new Operator(name, codes.contains(PERMISSION_OPERATE), codes.contains(PERMISSION_OVERRIDE));
    }

    /**
     * 校验操作人能不能对这条需求做这个动作，不能就报「当前由…处理，你不能操作」。
     *
     * @return true 表示这次是代操作（操作人不是处理人，靠代操作权限放行），调用方要在历史里写明
     */
    public boolean check(IntakeRecordEntity record, String action, String operatorUserName) {
        if (!enforced()) {
            return false;
        }
        return check(record, action, operator(operatorUserName));
    }

    boolean check(IntakeRecordEntity record, String action, Operator operator) {
        Handlers handlers = handlers(record, action);
        if (!handlers.restricted()) {
            return false;
        }
        if (operator.userName() != null && handlers.userNames().contains(operator.userName())) {
            return false;
        }
        if (operator.canOverride()) {
            return true;
        }
        throw new IllegalArgumentException("当前由" + handlers.text() + "处理，你不能操作");
    }

    /** 单条需求的处理人。 */
    public Handlers handlers(IntakeRecordEntity record, String action) {
        return resolveHandlers(record, action, loadRoles(record.getRequirementType()), displayNames());
    }

    /** 给一条需求算当前登录人能做的动作。 */
    public IntakeStageActions resolve(IntakeRecordEntity record, String demandStatus, Operator operator) {
        return resolve(record, demandStatus, operator, loadRoles(record.getRequirementType()), displayNames(), enforced());
    }

    /** 给一页需求算当前登录人能做的动作：开关、配置和账号各读一次。key 是需求 ID。 */
    public Map<Long, IntakeStageActions> resolveAll(List<IntakeRecordEntity> records, String operatorUserName) {
        Map<Long, IntakeStageActions> result = new LinkedHashMap<>();
        if (records == null || records.isEmpty()) {
            return result;
        }
        Operator operator = operator(operatorUserName);
        boolean enforced = enforced();
        Map<String, Map<String, String>> roles = new HashMap<>();
        Map<String, String> names = null;
        for (IntakeRecordEntity record : records) {
            if (record == null) {
                continue;
            }
            String type = record.getRequirementType();
            Map<String, String> roleMap = roles.computeIfAbsent(type == null ? "" : type, this::loadRoles);
            if (names == null) {
                names = displayNames();
            }
            result.put(record.getId(), resolve(record, record.getDemandStatus(), operator, roleMap, names, enforced));
        }
        return result;
    }

    /**
     * 当前阶段适用的动作：已暂停只有恢复；终态没有；其余是往前走的动作，加上回退（已收录除外）、暂停、关闭。
     * 开关关掉时不看处理人，有阶段操作权限就能做，与放开前一致。
     */
    IntakeStageActions resolve(IntakeRecordEntity record,
                               String demandStatus,
                               Operator operator,
                               Map<String, String> roles,
                               Map<String, String> names,
                               boolean enforced) {
        List<String> forward = forwardActions(record.getRequirementType(), demandStatus);
        String nextAction = forward.isEmpty() ? null : forward.get(0);
        Handlers nextHandlers = nextAction == null ? null : resolveHandlers(record, nextAction, roles, names);
        List<String> candidates = new ArrayList<>();
        if (demandStatus != null) {
            if (IntakeDemandStatusRules.PAUSED.equals(demandStatus)) {
                candidates.add(ACTION_RESUME);
            } else if (!IntakeDemandStatusRules.isTerminalStatus(demandStatus)) {
                candidates.addAll(forward);
                if (!IntakeDemandStatusRules.RECORDED.equals(demandStatus)) {
                    candidates.add(IntakeDemandStatusRules.ACTION_ROLLBACK_STAGE);
                }
                candidates.add(ACTION_PAUSE);
                candidates.add(IntakeDemandStatusRules.ACTION_CLOSE_REQUIREMENT);
            }
        }
        Map<String, IntakeStageActions.ActionHandler> actionHandlers = new LinkedHashMap<>();
        List<String> allowed = new ArrayList<>();
        boolean override = operator != null && operator.canOverride();
        boolean canOperate = operator != null && operator.canOperate();
        for (String action : candidates) {
            Handlers handlers = resolveHandlers(record, action, roles, names);
            actionHandlers.put(action, toActionHandler(handlers));
            if (record.getAnalysisPhase() == null && canOperate && mayDo(handlers, operator, enforced)) {
                allowed.add(action);
            }
        }
        return new IntakeStageActions(allowed,
                nextAction,
                nextHandlers == null ? null : nextHandlers.role(),
                nextHandlers == null ? null : roleName(nextHandlers.role()),
                nextHandlers == null ? List.of() : nextHandlers.userNames(),
                nextHandlers == null ? List.of() : nextHandlers.displayNames(),
                override,
                actionHandlers);
    }

    /** 操作人能不能做：开关关着、不限人、本人就是处理人、或者有代操作权限。 */
    private static boolean mayDo(Handlers handlers, Operator operator, boolean enforced) {
        return !enforced || !handlers.restricted()
                || (operator.userName() != null && handlers.userNames().contains(operator.userName()))
                || operator.canOverride();
    }

    private static IntakeStageActions.ActionHandler toActionHandler(Handlers handlers) {
        if (!handlers.restricted()) {
            return new IntakeStageActions.ActionHandler(IntakeStageHandlerEntity.ROLE_ANY, roleName(IntakeStageHandlerEntity.ROLE_ANY),
                    List.of(), List.of());
        }
        return new IntakeStageActions.ActionHandler(handlers.role(), roleName(handlers.role()),
                handlers.userNames(), handlers.displayNames());
    }

    /**
     * 阶段变化后给新阶段的处理人发站内信（跳到需求列表并定位这条需求）。处理人就是操作人本人的不发。
     * 新阶段没有下一步（已暂停、终态）时不发。发送失败只记日志，不影响已经完成的阶段变化。
     */
    public void notifyStageChanged(IntakeRecordEntity record, String demandStatus, String operatorUserName) {
        if (record == null || !enforced()) {
            return;
        }
        List<String> forward = forwardActions(record.getRequirementType(), demandStatus);
        if (forward.isEmpty()) {
            return;
        }
        Handlers handlers = handlers(record, forward.get(0));
        if (!handlers.restricted()) {
            return;
        }
        String name = trimToNull(record.getRequirementName());
        if (name == null) {
            name = "需求 #" + record.getId();
        }
        if (name.length() > TITLE_NAME_LIMIT) {
            name = name.substring(0, TITLE_NAME_LIMIT) + "…";
        }
        String title = "需求「" + name + "」已进入" + demandStatus + "，请处理";
        String content = "需求「" + name + "」已进入「" + demandStatus + "」，下一步是「"
                + actionName(forward.get(0)) + "」，请及时处理。";
        Set<String> recipients = new LinkedHashSet<>(handlers.userNames());
        recipients.remove(trimToNull(operatorUserName));
        for (String recipient : recipients) {
            try {
                notificationService.createSystemNotification(recipient, "INTAKE_STAGE", title, content,
                        record.getBusinessLineCode(), null,
                        "INTAKE_STAGE:" + record.getId() + ":" + demandStatus + ":" + recipient,
                        "/demands/list?intakeId=" + record.getId());
            } catch (RuntimeException ex) {
                // 不把需求名称和接收人写进日志。
                log.warn("阶段变化站内信发送失败，需求 ID={}，异常={}", record.getId(), ex.getClass().getSimpleName());
            }
        }
    }

    /** 按配置的角色取处理人账号；取不到时逐级退回，最后退回「任何有权限的人」。 */
    private Handlers resolveHandlers(IntakeRecordEntity record,
                                     String action,
                                     Map<String, String> roles,
                                     Map<String, String> names) {
        String role = roles.get(action);
        if (role == null || IntakeStageHandlerEntity.ROLE_ANY.equals(role)) {
            return Handlers.ANY;
        }
        if (IntakeStageHandlerEntity.ROLE_TEST_OWNER.equals(role)) {
            String tester = trimToNull(record.getTestOwnerUserName());
            if (tester != null) {
                return named(IntakeStageHandlerEntity.ROLE_TEST_OWNER, List.of(tester), names);
            }
        }
        if (IntakeStageHandlerEntity.ROLE_APPLICANT.equals(role)) {
            String applicant = trimToNull(record.getApplicantUserName());
            if (applicant != null) {
                return named(IntakeStageHandlerEntity.ROLE_APPLICANT, List.of(applicant), names);
            }
        }
        String owner = trimToNull(record.getDevelopmentOwnerUserName());
        if (owner != null) {
            return named(IntakeStageHandlerEntity.ROLE_DEV_OWNER, List.of(owner), names);
        }
        return Handlers.ANY;
    }

    private Handlers named(String role, List<String> userNames, Map<String, String> names) {
        List<String> displayNames = new ArrayList<>(userNames.size());
        for (String userName : userNames) {
            displayNames.add(names.getOrDefault(userName, userName));
        }
        return new Handlers(role, List.copyOf(userNames), List.copyOf(displayNames));
    }

    /** 某个需求类型各动作配置的处理人角色。 */
    private Map<String, String> loadRoles(String requirementType) {
        Map<String, String> roles = new HashMap<>();
        if (flowMapper == null) {
            return roles;
        }
        for (IntakeStageHandlerEntity handler : flowMapper.findStageHandlers(requirementType)) {
            if (trimToNull(handler.getActionCode()) != null && trimToNull(handler.getHandlerRole()) != null) {
                roles.put(handler.getActionCode(), handler.getHandlerRole());
            }
        }
        return roles;
    }

    /** 启用账号的显示名，按账号名索引。 */
    private Map<String, String> displayNames() {
        Map<String, String> names = new HashMap<>();
        if (userMapper == null) {
            return names;
        }
        List<UserOptionResponse> users = userMapper.findActiveUsers();
        if (users == null) {
            return names;
        }
        for (UserOptionResponse user : users) {
            String displayName = trimToNull(user.displayName());
            if (user.userName() != null && displayName != null) {
                names.putIfAbsent(user.userName(), displayName);
            }
        }
        return names;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
