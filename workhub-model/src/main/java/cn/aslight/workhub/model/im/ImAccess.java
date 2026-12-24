package cn.aslight.workhub.model.im;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 分身接口的地址与接入密钥（REQ-f28567e3，Design 3.2 的 access）。密钥只在建立绑定和调平台时用，不落明文、不回显；
 * toString 不带密钥，请求对象进了日志或异常消息也不会把它带出去。
 */
public record ImAccess(@NotBlank @Size(max = 255) String gateway,
                       @NotBlank @Size(max = 512) String token) {

    @Override
    public String toString() {
        return "ImAccess[gateway=" + gateway + ", token=***]";
    }
}
