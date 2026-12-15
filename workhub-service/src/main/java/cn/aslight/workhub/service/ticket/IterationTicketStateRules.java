package cn.aslight.workhub.service.ticket;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 迭代工单状态机规则（REQ-2c66af44）：
 * 待开发 → 开发中 → (开发完成) → 测试中 → 待验收 → 待上线 → 已上线；
 * 支持回退上一阶段（仅改状态不触发自动化）、测试/验收打回、任意非终态关闭与重开。
 */
public final class IterationTicketStateRules {

    public static final String PENDING_DEV = "PENDING_DEV";
    public static final String DEVELOPING = "DEVELOPING";
    public static final String DEVELOPMENT_COMPLETED = "DEVELOPMENT_COMPLETED";
    public static final String TESTING = "TESTING";
    public static final String PENDING_ACCEPTANCE = "PENDING_ACCEPTANCE";
    public static final String PENDING_RELEASE = "PENDING_RELEASE";
    public static final String RELEASED = "RELEASED";
    public static final String CLOSED = "CLOSED";

    public static final String ACTION_START_DEV = "START_DEV";
    public static final String ACTION_MARK_DEV_COMPLETED = "MARK_DEV_COMPLETED";
    public static final String ACTION_SUBMIT_TEST = "SUBMIT_TEST";
    public static final String ACTION_TEST_PASS = "TEST_PASS";
    public static final String ACTION_TEST_REJECT = "TEST_REJECT";
    public static final String ACTION_ACCEPT_PASS = "ACCEPT_PASS";
    public static final String ACTION_ACCEPT_REJECT = "ACCEPT_REJECT";
    public static final String ACTION_RELEASE_DONE = "RELEASE_DONE";
    public static final String ACTION_ROLLBACK_STAGE = "ROLLBACK_STAGE";
    public static final String ACTION_CLOSE = "CLOSE";
    public static final String ACTION_REOPEN = "REOPEN";

    public static final List<String> ALL_STATUSES = List.of(
            PENDING_DEV, DEVELOPING, DEVELOPMENT_COMPLETED, TESTING,
            PENDING_ACCEPTANCE, PENDING_RELEASE, RELEASED, CLOSED);

    private static final Map<String, String> LABELS = new LinkedHashMap<>();
    static {
        LABELS.put(PENDING_DEV, "待开发");
        LABELS.put(DEVELOPING, "开发中");
        LABELS.put(DEVELOPMENT_COMPLETED, "开发完成");
        LABELS.put(TESTING, "测试中");
        LABELS.put(PENDING_ACCEPTANCE, "待验收");
        LABELS.put(PENDING_RELEASE, "待上线");
        LABELS.put(RELEASED, "已上线");
        LABELS.put(CLOSED, "已关闭");
    }

    private IterationTicketStateRules() {
    }

    public static String label(String status) {
        return LABELS.getOrDefault(status, status == null ? "" : status);
    }

    public static boolean isKnownStatus(String status) {
        return status != null && LABELS.containsKey(status);
    }

    public static boolean isTerminal(String status) {
        return RELEASED.equals(status);
    }

    /** 根据当前状态计算前端可展示的合法动作列表。 */
    public static List<String> allowedActions(String status) {
        List<String> actions = new ArrayList<>();
        if (status == null) return actions;
        switch (status) {
            case PENDING_DEV -> {
                actions.add(ACTION_START_DEV);
                actions.add(ACTION_CLOSE);
            }
            case DEVELOPING -> {
                actions.add(ACTION_MARK_DEV_COMPLETED);
                actions.add(ACTION_SUBMIT_TEST);
                actions.add(ACTION_ROLLBACK_STAGE);
                actions.add(ACTION_CLOSE);
            }
            case DEVELOPMENT_COMPLETED -> {
                actions.add(ACTION_SUBMIT_TEST);
                actions.add(ACTION_ROLLBACK_STAGE);
                actions.add(ACTION_CLOSE);
            }
            case TESTING -> {
                actions.add(ACTION_TEST_PASS);
                actions.add(ACTION_TEST_REJECT);
                actions.add(ACTION_ROLLBACK_STAGE);
                actions.add(ACTION_CLOSE);
            }
            case PENDING_ACCEPTANCE -> {
                actions.add(ACTION_ACCEPT_PASS);
                actions.add(ACTION_ACCEPT_REJECT);
                actions.add(ACTION_ROLLBACK_STAGE);
                actions.add(ACTION_CLOSE);
            }
            case PENDING_RELEASE -> {
                actions.add(ACTION_RELEASE_DONE);
                actions.add(ACTION_ROLLBACK_STAGE);
                actions.add(ACTION_CLOSE);
            }
            case CLOSED -> actions.add(ACTION_REOPEN);
            default -> { }
        }
        return actions;
    }

    /** 计算跃迁后的目标状态；不合法跃迁直接抛出带中文原因的 IllegalArgumentException。 */
    public static String resolveNextStatus(String currentStatus, String action, String targetStatus, boolean hasDevCompleted) {
        if (!isKnownStatus(currentStatus)) {
            throw new IllegalArgumentException("未知的工单状态: " + currentStatus);
        }
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("流转动作不能为空");
        }
        String normalizedAction = action.trim().toUpperCase();
        if (RELEASED.equals(currentStatus)) {
            throw new IllegalArgumentException("已上线工单为终态，不允许继续流转");
        }
        return switch (normalizedAction) {
            case ACTION_START_DEV -> requireFrom(currentStatus, Set.of(PENDING_DEV), DEVELOPING, "仅「待开发」工单可开始开发");
            case ACTION_MARK_DEV_COMPLETED -> requireFrom(currentStatus, Set.of(DEVELOPING), DEVELOPMENT_COMPLETED, "仅「开发中」工单可标记开发完成");
            case ACTION_SUBMIT_TEST -> requireFrom(currentStatus, Set.of(DEVELOPING, DEVELOPMENT_COMPLETED), TESTING, "仅「开发中」或「开发完成」工单可提交测试");
            case ACTION_TEST_PASS -> requireFrom(currentStatus, Set.of(TESTING), PENDING_ACCEPTANCE, "仅「测试中」工单可确认测试通过");
            case ACTION_TEST_REJECT -> requireFrom(currentStatus, Set.of(TESTING), DEVELOPING, "仅「测试中」工单可执行测试打回");
            case ACTION_ACCEPT_PASS -> requireFrom(currentStatus, Set.of(PENDING_ACCEPTANCE), PENDING_RELEASE, "仅「待验收」工单可确认验收通过");
            case ACTION_ACCEPT_REJECT -> {
                if (!PENDING_ACCEPTANCE.equals(currentStatus)) {
                    throw new IllegalArgumentException("仅「待验收」工单可执行验收打回");
                }
                String target = targetStatus == null || targetStatus.isBlank() ? DEVELOPING : targetStatus.trim().toUpperCase();
                if (!Set.of(DEVELOPING, TESTING).contains(target)) {
                    throw new IllegalArgumentException("验收打回目标仅支持「开发中」或「测试中」");
                }
                yield target;
            }
            case ACTION_RELEASE_DONE -> requireFrom(currentStatus, Set.of(PENDING_RELEASE), RELEASED, "仅「待上线」工单可确认上线");
            case ACTION_ROLLBACK_STAGE -> resolvePreviousStatus(currentStatus, hasDevCompleted);
            case ACTION_CLOSE -> {
                if (CLOSED.equals(currentStatus)) {
                    throw new IllegalArgumentException("工单已处于关闭状态");
                }
                yield CLOSED;
            }
            case ACTION_REOPEN -> requireFrom(currentStatus, Set.of(CLOSED), PENDING_DEV, "仅「已关闭」工单可重新打开");
            default -> throw new IllegalArgumentException("不支持的工单流转动作: " + action);
        };
    }

    public static String resolvePreviousStatus(String currentStatus, boolean hasDevCompleted) {
        return switch (currentStatus) {
            case DEVELOPING -> PENDING_DEV;
            case DEVELOPMENT_COMPLETED -> DEVELOPING;
            case TESTING -> hasDevCompleted ? DEVELOPMENT_COMPLETED : DEVELOPING;
            case PENDING_ACCEPTANCE -> TESTING;
            case PENDING_RELEASE -> PENDING_ACCEPTANCE;
            default -> throw new IllegalArgumentException("当前阶段不支持回退上一阶段：" + label(currentStatus));
        };
    }

    private static String requireFrom(String current, Set<String> expected, String next, String errorMessage) {
        if (!expected.contains(current)) {
            throw new IllegalArgumentException(errorMessage);
        }
        return next;
    }
}
