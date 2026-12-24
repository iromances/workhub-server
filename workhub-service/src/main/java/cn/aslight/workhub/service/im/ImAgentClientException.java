package cn.aslight.workhub.service.im;

/**
 * 调用 IM 平台失败（REQ-f28567e3）。category 说明是哪一类失败，调用方据此决定停用绑定、重查任务、稍后重试还是放弃。
 * 消息里不会出现分身密钥，也不带平台返回的原文，可以进日志；需要细节时读 status、remoteCode、remoteMessage。
 */
public class ImAgentClientException extends RuntimeException {

    /** 失败的类别。 */
    public enum Category {
        /** 平台返回 401 或 403：分身密钥失效或被撤销，绑定应置为 TOKEN_INVALID 并停止心跳和轮询。 */
        TOKEN_INVALID,
        /** 平台返回 409：接单时表示任务已被接单或已是终态；交回时表示任务已终态、结果不再被接受。 */
        ALREADY_TAKEN,
        /** 连不上平台：连接被拒绝、连接超时、地址解析不了、连接中断。稍后重试。 */
        UNREACHABLE,
        /** 平台在限定时间内没有返回。请求可能已被处理，接单和交回后应先重查任务再决定下一步。 */
        TIMEOUT,
        /** 平台返回其他错误状态（如 404、422、429、5xx）。 */
        REMOTE_ERROR,
        /** 平台返回了 2xx，但内容不是约定的结构，或附件超过大小上限。 */
        BAD_RESPONSE
    }

    private final Category category;
    /** HTTP 状态码；没有拿到响应时为 0。 */
    private final int status;
    /** 平台错误体里的 code；没有时为 null。 */
    private final String remoteCode;
    /** 平台错误体里的 message（截到 200 字）；可能带原文，所以不进 getMessage()。 */
    private final String remoteMessage;

    ImAgentClientException(Category category, String message, int status, String remoteCode, String remoteMessage) {
        super(message);
        this.category = category;
        this.status = status;
        this.remoteCode = remoteCode;
        this.remoteMessage = remoteMessage;
    }

    public Category category() {
        return category;
    }

    public int status() {
        return status;
    }

    public String remoteCode() {
        return remoteCode;
    }

    public String remoteMessage() {
        return remoteMessage;
    }

    /** 是不是密钥失效（平台 401 或 403）。 */
    public boolean tokenInvalid() {
        return category == Category.TOKEN_INVALID;
    }
}
