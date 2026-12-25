package cn.aslight.workhub.model.ai;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 登记或替换个人 AI 密钥（REQ-d3447596）：明文只在本次请求内使用，任何响应都不回显。 */
public record AiPersonalKeySaveRequest(@NotBlank @Size(max = 512) String apiKey) {
}
