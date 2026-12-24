package cn.aslight.workhub.model.im;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 把 IM 用户对应到 WorkHub 账号的请求（REQ-f28567e3，Design 3.4）：{username}。 */
public record ImIdentityBindRequest(@NotBlank @Size(max = 64) String username) {
}
