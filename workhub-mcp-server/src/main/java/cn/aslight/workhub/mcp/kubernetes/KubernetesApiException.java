package cn.aslight.workhub.mcp.kubernetes;

import java.io.IOException;

/** K8s API 返回非 2xx。只保留状态码和 API 给出的原因与说明，不携带响应正文与凭据。 */
public class KubernetesApiException extends IOException {
    private final int status;
    private final String reason;
    private final String detail;

    KubernetesApiException(int status, String reason, String detail) {
        super("K8s API 请求失败（HTTP " + status + (reason == null || reason.isBlank() ? "" : "：" + reason) + "）");
        this.status = status;
        this.reason = reason == null ? "" : reason;
        this.detail = detail == null ? "" : detail;
    }

    public int status() {
        return status;
    }

    public String reason() {
        return reason;
    }

    /** API 的 Status 对象里的说明，例如容器还在创建中。 */
    public String detail() {
        return detail;
    }

    /** 与 API 的 Status 对象里常见的原因字段对应。 */
    public boolean hasReason(String expected) {
        return expected.equals(reason);
    }
}
