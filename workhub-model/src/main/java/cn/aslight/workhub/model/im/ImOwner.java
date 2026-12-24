package cn.aslight.workhub.model.im;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * IM 平台报文里的一个人（REQ-f28567e3，Design 3.2）：IM 用户标识、显示名，以及报文里可能带的邮箱（EXT-05，平台目前不传）。
 * 归属人和可用员工清单的查询条件都用它。
 */
public record ImOwner(@NotBlank @Size(max = 128) String imUserId,
                      @Size(max = 128) String displayName,
                      @Size(max = 128) String email) {
}
