package cn.aslight.workhub.model.ops;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 通报策略新增或修改请求（REQ-8537152e）。时限为空表示该项不检查。 */
public record NotifyPolicyRequest(
        @NotBlank(message = "业务线编码不能为空") @Size(max = 32, message = "业务线编码不能超过 32 个字符") String businessLineCode,
        @Size(max = 64, message = "环境编码不能超过 64 个字符") String environmentCode,
        @NotBlank(message = "级别不能为空") @Pattern(regexp = "P0|P1|P2|P3", message = "级别只能是 P0 至 P3") String severity,
        @NotEmpty(message = "通报渠道不能为空") List<@Pattern(regexp = "INBOX|WECOM", message = "通报渠道只能是 INBOX 或 WECOM") String> channels,
        @Min(value = 1, message = "响应时限必须在 1 到 44640 分钟之间") @Max(value = 44640, message = "响应时限必须在 1 到 44640 分钟之间") Integer respondMinutes,
        @Min(value = 1, message = "解决时限必须在 1 到 44640 分钟之间") @Max(value = 44640, message = "解决时限必须在 1 到 44640 分钟之间") Integer resolveMinutes,
        @Min(value = 1, message = "静默小时数必须在 1 到 2160 之间") @Max(value = 2160, message = "静默小时数必须在 1 到 2160 之间") Integer suppressHours,
        @Pattern(regexp = "CONTROL|FIX|SUBMIT|PLAN") String targetType,
        @Min(1) @Max(1440) Integer progressMinutes,
        @Pattern(regexp = "CN-2026") String calendarVersion,
        @Min(value = 1, message = "超时提醒间隔应为 1 至 1440 分钟")
        @Max(value = 1440, message = "超时提醒间隔应为 1 至 1440 分钟")
        @Digits(integer = 4, fraction = 0, message = "超时提醒间隔必须是整数分钟") Number overdueReminderMinutes) {
    public NotifyPolicyRequest(String businessLineCode, String environmentCode, String severity, List<String> channels,
                               Integer respondMinutes, Integer resolveMinutes, Integer suppressHours,
                               String targetType, Integer progressMinutes, String calendarVersion) {
        this(businessLineCode, environmentCode, severity, channels, respondMinutes, resolveMinutes, suppressHours,
                targetType, progressMinutes, calendarVersion, null);
    }

    public NotifyPolicyRequest(String businessLineCode, String environmentCode, String severity, List<String> channels,
                               Integer respondMinutes, Integer resolveMinutes, Integer suppressHours) {
        this(businessLineCode, environmentCode, severity, channels, respondMinutes, resolveMinutes, suppressHours,
                null, null, null);
    }
}
