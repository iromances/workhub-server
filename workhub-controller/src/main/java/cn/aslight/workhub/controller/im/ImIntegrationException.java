package cn.aslight.workhub.controller.im;

import java.util.Map;

/**
 * IM 接入相关接口失败时的错误码异常（REQ-f28567e3 T-03）。HTTP 状态表达含义，响应体 data 里带机器可读的 errorCode，
 * 由 {@link ImExceptionHandler} 统一转成响应，只作用于本包（cn.aslight.workhub.controller.im）的控制器。
 *
 * <p>面向 IM 平台的接口（/api/im/integration/**）用 Design 3.2 错误码表里的七项；登录态接口复用同一个类，
 * 另有 IM_IDENTITY_ALREADY_MAPPED、IM_AGENT_NOT_FOUND 两项。{@link Code#IM_UNAUTHORIZED} 不靠异常返回：
 * 密钥不对时请求到不了控制器，由 {@code ImIntegrationTokenFilter} 直接写出 401。
 *
 * <p>消息会原样返回给调用方，不要把密钥、群消息原文拼进去。
 */
public class ImIntegrationException extends RuntimeException {

    /** 错误码与 HTTP 状态。前七项是 Design 3.2 的错误码表；IM_VALIDATION_FAILED 的状态按 Tasks T-03 的验收条件取 400。
     * 后两项是 Design 没有定错误码、实施时补的。 */
    public enum Code {
        /** 密钥缺失或不符。 */
        IM_UNAUTHORIZED(401),
        /** 归属人没有 WorkHub 账号或账号停用。 */
        IM_OWNER_NOT_FOUND(404),
        /** 归属人没有 agent:view。 */
        IM_OWNER_FORBIDDEN(403),
        /** 这个 IM Agent 或这个数字员工已经绑过。 */
        IM_AGENT_ALREADY_BOUND(409),
        /** 用传来的密钥调平台 /me，返回的 Agent 编号对不上或被拒。 */
        IM_TOKEN_INVALID(422),
        /** 参数不合法。 */
        IM_VALIDATION_FAILED(400),
        /** WorkHub 调不通平台。 */
        IM_UNREACHABLE(502),
        /** 登录态接口：该 IM 用户或该账号已经对应过。Design 3.4 只定了 409，没有定错误码，这里补一个。 */
        IM_IDENTITY_ALREADY_MAPPED(409),
        /**
         * IM Agent 没有启用中的绑定（从来没有，或已经随删除同步作废）。改名、查状态时遇到。
         * Design 3.2 的表只定了「归属人不存在」的 404，这里是另一种 404，补一个码好让调用方分清。
         */
        IM_AGENT_NOT_FOUND(404);

        private final int status;

        Code(int status) {
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    private final Code code;

    private ImIntegrationException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public Code code() {
        return code;
    }

    public int status() {
        return code.status();
    }

    /** 响应体 data 里的内容：{"errorCode": "..."}。过滤器在进控制器之前拒绝时也用它，两处写出的结构一致。 */
    public static Map<String, String> errorData(Code code) {
        return Map.of("errorCode", code.name());
    }

    public static ImIntegrationException ownerNotFound(String message) {
        return new ImIntegrationException(Code.IM_OWNER_NOT_FOUND, message);
    }

    public static ImIntegrationException ownerForbidden(String message) {
        return new ImIntegrationException(Code.IM_OWNER_FORBIDDEN, message);
    }

    public static ImIntegrationException agentAlreadyBound(String message) {
        return new ImIntegrationException(Code.IM_AGENT_ALREADY_BOUND, message);
    }

    public static ImIntegrationException tokenInvalid(String message) {
        return new ImIntegrationException(Code.IM_TOKEN_INVALID, message);
    }

    public static ImIntegrationException invalid(String message) {
        return new ImIntegrationException(Code.IM_VALIDATION_FAILED, message);
    }

    public static ImIntegrationException unreachable(String message) {
        return new ImIntegrationException(Code.IM_UNREACHABLE, message);
    }

    public static ImIntegrationException identityAlreadyMapped(String message) {
        return new ImIntegrationException(Code.IM_IDENTITY_ALREADY_MAPPED, message);
    }

    public static ImIntegrationException agentNotFound(String message) {
        return new ImIntegrationException(Code.IM_AGENT_NOT_FOUND, message);
    }
}
