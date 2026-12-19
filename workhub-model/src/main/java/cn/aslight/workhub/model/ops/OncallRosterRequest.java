package cn.aslight.workhub.model.ops;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** 值班与责任表新增请求（REQ-8537152e）。业务线、环境、角色、用户构成唯一键，修改这四项请删除后重建。 */
public record OncallRosterRequest(
        @NotBlank(message = "业务线编码不能为空") @Size(max = 32, message = "业务线编码不能超过 32 个字符") String businessLineCode,
        @Size(max = 64, message = "环境编码不能超过 64 个字符") String environmentCode,
        @NotBlank(message = "角色不能为空") @Size(max = 32, message = "角色编码不能超过 32 个字符") String role,
        @NotBlank(message = "人员不能为空") @Size(max = 64, message = "用户名不能超过 64 个字符") String userName,
        Boolean enabled,
        @Size(max = 255, message = "备注不能超过 255 个字符") String remark) {

    /** 只允许改是否启用与备注；唯一键的四项不可改。 */
    public record Update(@NotNull(message = "是否启用不能为空") Boolean enabled,
                         @Size(max = 255, message = "备注不能超过 255 个字符") String remark) {
    }
}
