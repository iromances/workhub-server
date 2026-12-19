package cn.aslight.workhub.model.ops;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 通报策略新增或修改请求（REQ-8537152e）。时限为空表示该项不检查。 */
public record NotifyPolicyRequest(
        @NotBlank @Size(max = 32) String businessLineCode,
        @Size(max = 64) String environmentCode,
        @NotBlank @Pattern(regexp = "P0|P1|P2") String severity,
        @NotEmpty List<@Pattern(regexp = "INBOX|WECOM") String> channels,
        @Min(1) @Max(44640) Integer respondMinutes,
        @Min(1) @Max(44640) Integer resolveMinutes,
        @Min(1) @Max(2160) Integer suppressHours) {
}
