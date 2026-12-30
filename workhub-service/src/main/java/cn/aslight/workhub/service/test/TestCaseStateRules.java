package cn.aslight.workhub.service.test;

import cn.aslight.workhub.model.test.TestCaseEntity;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 用例库的取值规则（REQ-e28a2785，Design 3.4）。全部是静态方法，不依赖任何 bean。
 *
 * <p>状态流转：草稿 → 评审中 → 已评审；任何非废弃状态可以废弃；废弃和已评审都能退回草稿。</p>
 */
public final class TestCaseStateRules {
    private static final Map<String, Set<String>> TRANSITIONS = Map.of(
            TestCaseEntity.DRAFT, Set.of(TestCaseEntity.IN_REVIEW, TestCaseEntity.DEPRECATED),
            TestCaseEntity.IN_REVIEW, Set.of(TestCaseEntity.DRAFT, TestCaseEntity.REVIEWED, TestCaseEntity.DEPRECATED),
            TestCaseEntity.REVIEWED, Set.of(TestCaseEntity.DRAFT, TestCaseEntity.DEPRECATED),
            TestCaseEntity.DEPRECATED, Set.of(TestCaseEntity.DRAFT));

    private TestCaseStateRules() {
    }

    /** 允许的状态流转。 */
    public static boolean canTransit(String from, String to) {
        Set<String> targets = TRANSITIONS.get(from);
        return targets != null && targets.contains(to);
    }

    /** 内容可以改的状态；已评审的用例改了内容会退回草稿。 */
    public static boolean contentEditable(String status) {
        return !TestCaseEntity.DEPRECATED.equals(status);
    }

    public static String normalizeStatus(String raw) {
        String status = upper(raw);
        if (!TestCaseEntity.STATUSES.contains(status)) {
            throw new IllegalArgumentException("用例状态只能是：" + String.join("、", TestCaseEntity.STATUSES));
        }
        return status;
    }

    /** 优先级：认 P0–P3，也认 Excel 里的「紧急 / 高 / 中 / 低」和英文。认不出来抛错。 */
    public static String normalizePriority(String raw, String fallback) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return fallback;
        }
        String upper = value.toUpperCase(Locale.ROOT);
        if (TestCaseEntity.PRIORITIES.contains(upper)) {
            return upper;
        }
        return switch (upper) {
            case "紧急", "CRITICAL" -> "P0";
            case "高", "HIGH" -> "P1";
            case "中", "MEDIUM" -> "P2";
            case "低", "LOW" -> "P3";
            default -> throw new IllegalArgumentException("优先级「" + value + "」不认识，只能是 P0、P1、P2、P3");
        };
    }

    /** 类型：功能 / 接口 / 界面 / 性能 / 安全，认编码、中文和英文；集成测试归到功能。 */
    public static String normalizeType(String raw, String fallback) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return fallback;
        }
        String upper = value.toUpperCase(Locale.ROOT);
        if (TestCaseEntity.CASE_TYPES.contains(upper)) {
            return upper;
        }
        return switch (upper) {
            case "功能", "功能测试", "FUNCTIONAL", "集成", "集成测试", "INTEGRATION" -> "FUNCTION";
            case "接口", "接口测试", "API测试" -> "API";
            case "界面", "界面测试", "UI测试" -> "UI";
            case "性能", "性能测试" -> "PERFORMANCE";
            case "安全", "安全测试" -> "SECURITY";
            default -> throw new IllegalArgumentException("用例类型「" + value + "」不认识，只能是："
                    + String.join("、", TestCaseEntity.CASE_TYPES));
        };
    }

    /** 挂接类型：新写或复用，留空按新写。 */
    public static String normalizeLinkType(String raw) {
        String value = upper(raw);
        if (value.isEmpty()) {
            return TestCaseEntity.LINK_NEW;
        }
        if (!List.of(TestCaseEntity.LINK_NEW, TestCaseEntity.LINK_REUSE).contains(value)) {
            throw new IllegalArgumentException("挂接类型只能是 NEW（新写）或 REUSE（复用）");
        }
        return value;
    }

    /** 判断一条用例算不算回归集：P0 或 P1。 */
    public static boolean regression(String priority) {
        return TestCaseEntity.REGRESSION_PRIORITIES.contains(priority);
    }

    private static String upper(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
    }
}
