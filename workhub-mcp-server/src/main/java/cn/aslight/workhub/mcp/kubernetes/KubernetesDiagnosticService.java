package cn.aslight.workhub.mcp.kubernetes;

import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.security.ServerFileContentMasker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;

/**
 * 已登记工作负载的只读诊断：状态、事件和容器日志。
 * 只读取目标所在的命名空间，Pod 必须经控制器 UID 链确认属于该 Deployment；没有任何 exec、写操作或 Secret 读取。
 */
public class KubernetesDiagnosticService {
    public static final int DEFAULT_MAX_LINES = 200;
    public static final int MAX_LINES = 1000;
    public static final int DEFAULT_TIMEOUT_SECONDS = 10;
    public static final int MAX_TIMEOUT_SECONDS = 30;
    public static final int DEFAULT_MAX_BYTES = 64 * 1024;
    public static final int MAX_BYTES = 256 * 1024;
    public static final int DEFAULT_MAX_EVENTS = 50;
    public static final int MAX_EVENTS = 100;
    public static final int DEFAULT_SINCE_SECONDS = 15 * 60;
    public static final int MAX_SINCE_SECONDS = 30 * 60;
    static final int MAX_PODS = 50;
    static final int MAX_EVENT_SOURCE_PODS = 20;
    static final int MAX_MESSAGE_CHARS = 1000;
    static final int MAX_CONCURRENT_PER_CLUSTER = 8;
    private static final int MAX_AUDIT_ERROR_CHARS = 500;

    /** 目标的读取限额，已由服务端收敛到上限内。 */
    public record Limits(int maxLines, int timeoutSeconds, int maxBytes, int maxEvents) {
    }

    private final ObjectMapper json = new ObjectMapper();
    private final ServerFileContentMasker masker = new ServerFileContentMasker();
    private final ConcurrentMap<String, Semaphore> gates = new ConcurrentHashMap<>();
    private final McpAuditLogger auditLogger;

    public KubernetesDiagnosticService(McpAuditLogger auditLogger) {
        this.auditLogger = auditLogger;
    }

    /** 集群级只读探测：只读版本信息，不触碰任何工作负载。 */
    public Map<String, Object> probe(KubernetesConnection connection) {
        return execute("k8s_probe", connection, null, null, null, new Limits(0, DEFAULT_TIMEOUT_SECONDS, 0, 0), client -> {
            JsonNode version = client.getJson("/version");
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("gitVersion", version.path("gitVersion").asText(null));
            result.put("major", version.path("major").asText(null));
            result.put("minor", version.path("minor").asText(null));
            result.put("platform", version.path("platform").asText(null));
            return result;
        });
    }

    /** 逐个核对已登记的工作负载是否能在命名空间内读到；返回读不到的名称。 */
    public List<String> missingWorkloads(KubernetesConnection connection, String namespace, List<String> workloads) {
        requireLabel(namespace, "命名空间");
        return execute("k8s_verify", connection, namespace, null, null,
                new Limits(0, DEFAULT_TIMEOUT_SECONDS, 0, 0), client -> {
            List<String> missing = new ArrayList<>();
            for (String workload : workloads) {
                try {
                    deployment(client, namespace, workload);
                } catch (KubernetesApiException ex) {
                    if (ex.status() == 404) missing.add(workload);
                    else throw ex;
                }
            }
            return missing;
        });
    }

    public Map<String, Object> workloadStatus(KubernetesConnection connection, String namespace, String workload, Limits limits) {
        requireLabel(namespace, "命名空间");
        requireWorkload(workload);
        return execute("k8s_workload_status", connection, namespace, workload, null, limits, client -> {
            JsonNode deployment = deployment(client, namespace, workload);
            List<JsonNode> pods = ownedPods(client, namespace, deployment);
            Map<String, Object> result = base(connection, namespace, workload);
            result.put("deployment", deploymentSummary(deployment));
            result.put("podCount", pods.size());
            result.put("truncated", pods.size() > MAX_PODS);
            result.put("pods", pods.stream().limit(MAX_PODS).map(KubernetesDiagnosticService::podSummary).toList());
            return result;
        });
    }

    public Map<String, Object> events(KubernetesConnection connection, String namespace, String workload,
                                      String podRef, Limits limits) {
        requireLabel(namespace, "命名空间");
        requireWorkload(workload);
        if (podRef != null && !podRef.isBlank()) requireLabel(podRef, "Pod 名称");
        return execute("k8s_events", connection, namespace, workload, podRef, limits, client -> {
            JsonNode deployment = deployment(client, namespace, workload);
            List<JsonNode> pods = podRef == null || podRef.isBlank() ? ownedPods(client, namespace, deployment)
                    : List.of(requireOwnedPod(client, namespace, deployment, podRef));
            List<String> uids = new ArrayList<>();
            uids.add(deployment.path("metadata").path("uid").asText());
            pods.stream().limit(MAX_EVENT_SOURCE_PODS).forEach(pod -> uids.add(pod.path("metadata").path("uid").asText()));
            List<Map<String, Object>> events = new ArrayList<>();
            for (String uid : uids) {
                if (uid.isBlank()) continue;
                JsonNode list = client.getJson("/api/v1/namespaces/" + KubernetesApiClient.encode(namespace)
                        + "/events?fieldSelector=" + KubernetesApiClient.encode("involvedObject.uid=" + uid));
                for (JsonNode event : list.path("items")) events.add(eventSummary(event));
            }
            events.sort(Comparator.comparing((Map<String, Object> event) -> String.valueOf(event.get("time"))).reversed());
            Map<String, Object> result = base(connection, namespace, workload);
            result.put("podRef", podRef == null || podRef.isBlank() ? null : podRef);
            result.put("truncated", events.size() > limits.maxEvents());
            result.put("events", events.stream().limit(Math.max(limits.maxEvents(), 1)).toList());
            return result;
        });
    }

    public Map<String, Object> podLogs(KubernetesConnection connection, String namespace, String workload, String podRef,
                                       String container, boolean previous, Integer lines, Integer sinceSeconds, Limits limits) {
        requireLabel(namespace, "命名空间");
        requireWorkload(workload);
        requireLabel(podRef, "Pod 名称");
        // 单容器 Pod 可以不传 container；多容器时必须指明
        boolean named = container != null && !container.isBlank();
        if (named) requireLabel(container, "容器名称");
        int tail = clamp(lines, DEFAULT_MAX_LINES, limits.maxLines());
        int since = clamp(sinceSeconds, DEFAULT_SINCE_SECONDS, MAX_SINCE_SECONDS);
        return execute("k8s_pod_logs", connection, namespace, workload, podRef, limits, client -> {
            JsonNode deployment = deployment(client, namespace, workload);
            JsonNode pod = requireOwnedPod(client, namespace, deployment, podRef);
            List<String> declared = new ArrayList<>();
            for (JsonNode spec : pod.path("spec").path("containers")) declared.add(spec.path("name").asText());
            String target = named ? container : declared.size() == 1 ? declared.getFirst() : null;
            if (target == null) throw new IllegalArgumentException("Pod 有多个容器，请指定 container：" + String.join("、", declared));
            if (!declared.contains(target)) throw new IllegalArgumentException("容器不属于该 Pod：" + target);
            String path = "/api/v1/namespaces/" + KubernetesApiClient.encode(namespace) + "/pods/" + KubernetesApiClient.encode(podRef)
                    + "/log?container=" + KubernetesApiClient.encode(target) + "&timestamps=true&tailLines=" + tail
                    + "&sinceSeconds=" + since + (previous ? "&previous=true" : "");
            Map<String, Object> result = base(connection, namespace, workload);
            result.put("podRef", podRef);
            result.put("container", target);
            result.put("previous", previous);
            try {
                KubernetesApiClient.LogText text = client.getText(path, limits.maxBytes());
                result.put("content", masker.mask(text.text()));
                result.put("truncated", text.truncated());
                result.put("previousAvailable", previous);
            } catch (KubernetesApiException ex) {
                // 上次容器已不存在、容器还在创建中，都不是故障，分开说明
                if (previous && (ex.status() == 404 || ex.hasReason("NoPreviousContainerPod"))) {
                    result.put("content", "");
                    result.put("truncated", false);
                    result.put("previousAvailable", false);
                } else if (ex.status() == 400 && !previous) {
                    result.put("content", "");
                    result.put("truncated", false);
                    result.put("available", false);
                    result.put("reason", ex.detail().isEmpty() ? ex.reason() : ex.detail());
                } else {
                    throw ex;
                }
            }
            return result;
        });
    }

    // ================= 内部 =================

    private interface Call {
        Object run(KubernetesApiClient client) throws IOException;
    }

    /** 每个集群限流、按限额建连接、统一翻译错误并写审计；审计不记录返回内容。 */
    private <T> T execute(String tool, KubernetesConnection connection, String namespace, String workload, String pod,
                          Limits limits, Call call) {
        Instant startedAt = Instant.now();
        Semaphore gate = gates.computeIfAbsent(connection.apiBaseUrl(), ignored -> new Semaphore(MAX_CONCURRENT_PER_CLUSTER));
        if (!gate.tryAcquire()) {
            audit(tool, connection, namespace, workload, pod, limits, "BUSY", startedAt, null);
            throw new KubernetesBusyException();
        }
        try (KubernetesApiClient client = new KubernetesApiClient(connection, Duration.ofSeconds(Math.max(limits.timeoutSeconds(), 1)), json)) {
            @SuppressWarnings("unchecked")
            T result = (T) call.run(client);
            audit(tool, connection, namespace, workload, pod, limits, "SUCCEEDED", startedAt, null);
            return result;
        } catch (KubernetesBusyException | IllegalArgumentException ex) {
            audit(tool, connection, namespace, workload, pod, limits, "REJECTED", startedAt, ex);
            throw ex;
        } catch (IOException | UncheckedIo ex) {
            IllegalArgumentException translated = translate(ex instanceof UncheckedIo unchecked ? unchecked.cause() : (IOException) ex);
            audit(tool, connection, namespace, workload, pod, limits, "FAILED", startedAt, translated);
            throw translated;
        } finally {
            // 无论成败都要归还，否则同一集群累计 8 次调用后会被永久判为繁忙
            gate.release();
        }
    }

    static IllegalArgumentException translate(IOException ex) {
        if (ex instanceof KubernetesApiException api) {
            if (api.status() == 404) return new IllegalArgumentException("对象不存在或只读身份无权读取");
            if (api.status() == 401 || api.status() == 403) return new IllegalArgumentException("只读身份无权执行该读取（HTTP " + api.status() + (api.reason().isEmpty() ? "" : "：" + api.reason()) + "）");
            return new IllegalArgumentException(api.getMessage());
        }
        // JDK HttpClient 可能把连接失败、握手失败包在外层异常里，沿 cause 链找根因
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpTimeoutException) return new IllegalArgumentException("K8s API 请求超时，请缩小范围或稍后重试");
            // 地址不在证书的 SAN 里（JDK 对 IP 地址只认 iPAddress 项）时提示去核对地址，免得只让人怀疑 CA；Rancher 自动生成的证书常不含节点 IP
            if ((cause instanceof SSLException || cause instanceof java.security.cert.CertificateException)
                    && String.valueOf(cause.getMessage()).contains("subject alternative name")) {
                return new IllegalArgumentException("与 K8s API 的 TLS 握手失败：入口地址不在证书里。"
                        + "请改用证书包含的域名（例如 rancher.<IP 去点连中划线>.nip.io），或让运维签发含该地址的证书");
            }
            if (cause instanceof SSLException) return new IllegalArgumentException("与 K8s API 的 TLS 握手失败，请核对 CA 证书");
            if (cause instanceof ConnectException) return new IllegalArgumentException("无法连接 K8s API，请核对地址与网络");
        }
        return new IllegalArgumentException(ex.getMessage() == null ? "K8s API 请求失败" : ex.getMessage());
    }

    private void audit(String tool, KubernetesConnection connection, String namespace, String workload, String pod,
                       Limits limits, String status, Instant startedAt, Exception error) {
        if (auditLogger == null) return;
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("tool", tool);
        fields.put("resourceType", "KUBERNETES");
        fields.put("apiBaseUrl", connection.apiBaseUrl());
        fields.put("namespace", namespace);
        fields.put("workload", workload);
        fields.put("pod", pod);
        fields.put("limits", Map.of("maxLines", limits.maxLines(), "timeoutSeconds", limits.timeoutSeconds(),
                "maxBytes", limits.maxBytes(), "maxEvents", limits.maxEvents()));
        fields.put("status", status);
        fields.put("durationMillis", Duration.between(startedAt, Instant.now()).toMillis());
        fields.put("error", error == null || error.getMessage() == null ? ""
                : error.getMessage().substring(0, Math.min(error.getMessage().length(), MAX_AUDIT_ERROR_CHARS)));
        auditLogger.record(fields);
    }

    private static int clamp(Integer value, int fallback, int max) {
        if (value == null) return fallback;
        if (value <= 0) throw new IllegalArgumentException("参数必须大于 0");
        return Math.min(value, max);
    }

    /** 与 K8s 的 DNS-1123 标签一致：小写字母、数字、中划线，首尾为字母或数字。 */
    public static String requireLabel(String value, String field) {
        if (value == null || !value.matches("[a-z0-9]([-a-z0-9]*[a-z0-9])?") || value.length() > 63) {
            throw new IllegalArgumentException(field + "不符合 K8s 命名规则");
        }
        return value;
    }

    public static String requireWorkload(String value) {
        if (value == null || !value.matches("[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*") || value.length() > 253) {
            throw new IllegalArgumentException("工作负载名称不符合 K8s 命名规则");
        }
        return value;
    }

    private static Map<String, Object> base(KubernetesConnection connection, String namespace, String workload) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("namespace", namespace);
        result.put("workload", workload);
        result.put("observedAt", Instant.now().toString());
        return result;
    }

    private JsonNode deployment(KubernetesApiClient client, String namespace, String workload) throws IOException {
        return client.getJson("/apis/apps/v1/namespaces/" + KubernetesApiClient.encode(namespace)
                + "/deployments/" + KubernetesApiClient.encode(workload));
    }

    private static JsonNode controllerRef(JsonNode object, String kind) {
        JsonNode found = null;
        for (JsonNode owner : object.path("metadata").path("ownerReferences")) {
            if (!kind.equals(owner.path("kind").asText())) continue;
            if (owner.path("controller").asBoolean(false)) return owner;
            if (found == null) found = owner;
        }
        return found;
    }

    /** 按标签选择器列出 Pod，再逐个核对它的 ReplicaSet 是否属于该 Deployment；核对不了的 Pod 不返回。 */
    private List<JsonNode> ownedPods(KubernetesApiClient client, String namespace, JsonNode deployment) throws IOException {
        StringBuilder selector = new StringBuilder();
        for (var entry : deployment.path("spec").path("selector").path("matchLabels").properties()) {
            if (!selector.isEmpty()) selector.append(',');
            selector.append(entry.getKey()).append('=').append(entry.getValue().asText());
        }
        if (selector.isEmpty()) return List.of();
        JsonNode list = client.getJson("/api/v1/namespaces/" + KubernetesApiClient.encode(namespace)
                + "/pods?labelSelector=" + KubernetesApiClient.encode(selector.toString()));
        String uid = deployment.path("metadata").path("uid").asText();
        Map<String, Boolean> confirmed = new HashMap<>();
        List<JsonNode> owned = new ArrayList<>();
        for (JsonNode pod : list.path("items")) {
            JsonNode owner = controllerRef(pod, "ReplicaSet");
            if (owner == null || uid.isBlank()) continue;
            Boolean ours = confirmed.computeIfAbsent(owner.path("name").asText(),
                    name -> replicaSetBelongsTo(client, namespace, name, uid));
            if (Boolean.TRUE.equals(ours)) owned.add(pod);
        }
        owned.sort(Comparator.comparing((JsonNode pod) -> pod.path("metadata").path("creationTimestamp").asText()).reversed());
        return owned;
    }

    private boolean replicaSetBelongsTo(KubernetesApiClient client, String namespace, String replicaSet, String deploymentUid) {
        try {
            JsonNode owner = controllerRef(client.getJson("/apis/apps/v1/namespaces/" + KubernetesApiClient.encode(namespace)
                    + "/replicasets/" + KubernetesApiClient.encode(replicaSet)), "Deployment");
            return owner != null && deploymentUid.equals(owner.path("uid").asText());
        } catch (KubernetesApiException ex) {
            if (ex.status() == 404) return false;
            throw new UncheckedIo(ex);
        } catch (IOException ex) {
            throw new UncheckedIo(ex);
        }
    }

    private JsonNode requireOwnedPod(KubernetesApiClient client, String namespace, JsonNode deployment, String podRef) throws IOException {
        JsonNode pod = client.getJson("/api/v1/namespaces/" + KubernetesApiClient.encode(namespace) + "/pods/" + KubernetesApiClient.encode(podRef));
        JsonNode owner = controllerRef(pod, "ReplicaSet");
        String uid = deployment.path("metadata").path("uid").asText();
        try {
            if (owner == null || uid.isBlank() || !replicaSetBelongsTo(client, namespace, owner.path("name").asText(), uid)) {
                throw new IllegalArgumentException("Pod 不属于该工作负载，或已被替换，请重新获取状态");
            }
        } catch (UncheckedIo ex) {
            throw ex.cause();
        }
        return pod;
    }

    /** computeIfAbsent 的映射函数不能抛受检异常，用它把异常带出去再还原。 */
    private static final class UncheckedIo extends RuntimeException {
        private final IOException cause;

        UncheckedIo(IOException cause) {
            super(cause.getMessage(), cause);
            this.cause = cause;
        }

        IOException cause() {
            return cause;
        }
    }

    private static Map<String, Object> deploymentSummary(JsonNode deployment) {
        JsonNode spec = deployment.path("spec");
        JsonNode status = deployment.path("status");
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("generation", deployment.path("metadata").path("generation").asLong(0));
        summary.put("observedGeneration", status.path("observedGeneration").asLong(0));
        summary.put("replicas", spec.path("replicas").asLong(1));
        summary.put("statusReplicas", status.path("replicas").asLong(0));
        summary.put("readyReplicas", status.path("readyReplicas").asLong(0));
        summary.put("updatedReplicas", status.path("updatedReplicas").asLong(0));
        summary.put("availableReplicas", status.path("availableReplicas").asLong(0));
        summary.put("unavailableReplicas", status.path("unavailableReplicas").asLong(0));
        summary.put("strategy", spec.path("strategy").path("type").asText(null));
        List<Map<String, Object>> conditions = new ArrayList<>();
        for (JsonNode condition : status.path("conditions")) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", condition.path("type").asText());
            item.put("status", condition.path("status").asText());
            item.put("reason", condition.path("reason").asText(null));
            item.put("lastUpdateTime", condition.path("lastUpdateTime").asText(null));
            item.put("message", truncate(condition.path("message").asText(null)));
            conditions.add(item);
        }
        summary.put("conditions", conditions);
        return summary;
    }

    private static Map<String, Object> podSummary(JsonNode pod) {
        JsonNode metadata = pod.path("metadata");
        JsonNode status = pod.path("status");
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", metadata.path("name").asText());
        item.put("phase", status.path("phase").asText(null));
        item.put("ready", condition(status, "Ready"));
        item.put("restarts", sumRestarts(status.path("containerStatuses")));
        item.put("createdAt", metadata.path("creationTimestamp").asText(null));
        if (metadata.hasNonNull("deletionTimestamp")) item.put("terminating", true);
        if (metadata.hasNonNull("nodeName")) item.put("node", metadata.path("nodeName").asText());
        List<Map<String, Object>> containers = new ArrayList<>();
        for (JsonNode container : status.path("containerStatuses")) containers.add(containerSummary(container));
        item.put("containers", containers);
        return item;
    }

    private static Map<String, Object> containerSummary(JsonNode container) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", container.path("name").asText());
        item.put("image", container.path("image").asText(null));
        item.put("ready", container.path("ready").asBoolean(false));
        item.put("restarts", container.path("restartCount").asLong(0));
        String state = container.path("state").properties().stream().map(Map.Entry::getKey).findFirst().orElse("unknown");
        JsonNode detail = container.path("state").path(state);
        item.put("state", state);
        item.put("reason", "running".equals(state) ? detail.path("startedAt").asText(null) : detail.path("reason").asText(null));
        return item;
    }

    private Map<String, Object> eventSummary(JsonNode event) {
        Map<String, Object> item = new LinkedHashMap<>();
        String time = event.path("lastTimestamp").asText(null);
        if (time == null || time.isBlank()) time = event.path("eventTime").asText(null);
        if (time == null || time.isBlank()) time = event.path("firstTimestamp").asText(null);
        if (time == null || time.isBlank()) time = event.path("metadata").path("creationTimestamp").asText(null);
        item.put("time", time);
        item.put("type", event.path("type").asText(null));
        item.put("reason", event.path("reason").asText(null));
        item.put("count", event.path("count").asLong(1));
        item.put("object", event.path("involvedObject").path("kind").asText(null) + "/"
                + event.path("involvedObject").path("name").asText(null));
        item.put("message", truncate(masker.mask(event.path("message").asText(""))));
        return item;
    }

    private static Boolean condition(JsonNode status, String type) {
        for (JsonNode condition : status.path("conditions")) {
            if (type.equals(condition.path("type").asText())) return "True".equals(condition.path("status").asText());
        }
        return null;
    }

    private static long sumRestarts(JsonNode containers) {
        long total = 0;
        for (JsonNode container : containers) total += container.path("restartCount").asLong(0);
        return total;
    }

    private static String truncate(String value) {
        return value == null || value.length() <= MAX_MESSAGE_CHARS ? value : value.substring(0, MAX_MESSAGE_CHARS) + "…";
    }
}
