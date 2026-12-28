package cn.aslight.workhub.mcp.kubernetes;

/**
 * 同一集群的并发请求已到上限。调用方稍后重试即可，不代表集群或目标有异常。
 */
public class KubernetesBusyException extends IllegalStateException {
    public KubernetesBusyException() {
        super("K8s 集群访问繁忙，请稍后重试");
    }
}
