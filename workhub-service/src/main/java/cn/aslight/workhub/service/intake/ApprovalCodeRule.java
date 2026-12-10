package cn.aslight.workhub.service.intake;

import java.time.LocalDate;
import java.time.DateTimeException;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型从截图中读出的审批编号是否可以采用。
 *
 * <p>规则来自平台内已有审批单的归纳：钉钉审批编号共 12 位数字，前 8 位是提交日期（yyyyMMdd），后 4 位是当日流水号。
 * 只校验模型读出的值；人工填写的编号是事实来源，不经过这里。</p>
 */
public final class ApprovalCodeRule {

    static final int LENGTH = 12;
    /** 有截图可读却没有读出审批编号时的失败原因，写在识别的错误摘要最前面。 */
    static final String MISSING_CODE_FAILURE =
            "未识别到审批编号：截图或附件中未能读出审批编号，需求不进入业务流程。请重试识别";
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final Pattern SUBMITTED_DATE = Pattern.compile("(\\d{4})\\D(\\d{1,2})\\D(\\d{1,2})");
    private static final DateTimeFormatter CODE_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter DISPLAY_DATE = DateTimeFormatter.ofPattern("yyyy/M/d");
    private static final int DISPLAY_CODE_LIMIT = 32;

    private ApprovalCodeRule() {
    }

    /** 模型没有给出编号。 */
    static boolean isMissing(String approvalCode) {
        return trimToNull(approvalCode) == null;
    }

    /** 可采用或没有编号时返回 null；否则返回给用户看的完整说明。 */
    public static String check(String approvalCode, String submittedTime) {
        String reason = reason(approvalCode, submittedTime);
        if (reason == null) {
            return null;
        }
        String suggestion = suggest(approvalCode, submittedTime);
        return reason + "，未采用该编号。" + (suggestion == null
                ? "请对照截图核对后手工填写审批编号"
                : "按规则推断可能为「" + suggestion + "」，请对照截图核对后手工填写");
    }

    /** 不可采用的原因；可采用时为 null。 */
    static String reason(String approvalCode, String submittedTime) {
        String code = trimToNull(approvalCode);
        if (code == null) {
            return null;
        }
        String shown = abbreviate(code);
        if (code.length() != LENGTH || !DIGITS.matcher(code).matches()) {
            boolean digitsOnly = DIGITS.matcher(code).matches();
            return "审批编号识别为「" + shown + "」" + (digitsOnly ? "，共 " + code.length() + " 位" : "")
                    + "，应为 " + LENGTH + " 位数字";
        }
        LocalDate submittedDate = parseSubmittedDate(submittedTime);
        if (submittedDate != null && !code.startsWith(submittedDate.format(CODE_DATE))) {
            return "审批编号识别为「" + shown + "」，前 8 位与提交时间「" + submittedDate.format(DISPLAY_DATE) + "」不一致";
        }
        return null;
    }

    /**
     * 读成 13 位、前 8 位等于提交日期、后 5 位以 0 开头时，去掉末段首个 0 得到的 12 位编号；其余情况无法推断，返回 null。
     * 推断值只用于提示，不代替人工确认。
     */
    static String suggest(String approvalCode, String submittedTime) {
        String code = trimToNull(approvalCode);
        LocalDate submittedDate = parseSubmittedDate(submittedTime);
        if (code == null || code.length() != LENGTH + 1 || !DIGITS.matcher(code).matches() || submittedDate == null) {
            return null;
        }
        String datePart = code.substring(0, 8);
        String serialPart = code.substring(8);
        if (!datePart.equals(submittedDate.format(CODE_DATE)) || !serialPart.startsWith("0")) {
            return null;
        }
        return datePart + serialPart.substring(1);
    }

    private static LocalDate parseSubmittedDate(String submittedTime) {
        String normalized = trimToNull(submittedTime);
        if (normalized == null) {
            return null;
        }
        Matcher matcher = SUBMITTED_DATE.matcher(normalized);
        if (!matcher.find()) {
            return null;
        }
        try {
            return LocalDate.of(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)), Integer.parseInt(matcher.group(3)));
        } catch (DateTimeException | NumberFormatException ex) {
            return null;
        }
    }

    private static String abbreviate(String code) {
        return code.length() <= DISPLAY_CODE_LIMIT ? code : code.substring(0, DISPLAY_CODE_LIMIT) + "…";
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
