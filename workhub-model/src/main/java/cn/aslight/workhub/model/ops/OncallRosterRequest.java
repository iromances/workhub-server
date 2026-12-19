package cn.aslight.workhub.model.ops;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** 值班与责任表新增请求（REQ-8537152e）。业务线、环境、角色、用户构成唯一键，修改这四项请删除后重建。 */
public record OncallRosterRequest(
        @NotBlank @Size(max = 32) String businessLineCode,
        @Size(max = 64) String environmentCode,
        @NotBlank @Size(max = 32) String role,
        @NotBlank @Size(max = 64) String userName,
        Boolean enabled,
        @Size(max = 255) String remark) {

    /** 只允许改是否启用与备注；唯一键的四项不可改。 */
    public record Update(@NotNull Boolean enabled, @Size(max = 255) String remark) {
    }
}
