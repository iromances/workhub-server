package cn.aslight.workhub.mcp.kubernetes;

import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static cn.aslight.workhub.mcp.kubernetes.KubernetesStubServer.API;
import static cn.aslight.workhub.mcp.kubernetes.KubernetesStubServer.APPS;
import static cn.aslight.workhub.mcp.kubernetes.KubernetesStubServer.DEPLOYMENT;
import static cn.aslight.workhub.mcp.kubernetes.KubernetesStubServer.TOKEN;
import static cn.aslight.workhub.mcp.kubernetes.KubernetesStubServer.event;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KubernetesDiagnosticServiceTest {

    private static final KubernetesDiagnosticService.Limits LIMITS =
            new KubernetesDiagnosticService.Limits(200, 10, 65536, 50);
    private static final String POD = "ol-gateway-7d9f-abcde";

    @TempDir
    Path tempDir;

    private KubernetesStubServer stub;
    private KubernetesConnection connection;
    private Path auditLog;
    private KubernetesDiagnosticService service;

    @BeforeEach
    void setUp() throws Exception {
        stub = new KubernetesStubServer();
        connection = stub.connection();
        auditLog = tempDir.resolve("k8s-audit.jsonl");
        service = new KubernetesDiagnosticService(new McpAuditLogger(new ObjectMapper(), auditLog));
    }

    @AfterEach
    void tearDown() {
        stub.close();
    }

    @Test
    void probeReadsOnlyTheVersionEndpoint() {
        stub.ok("/version", "{\"gitVersion\":\"v1.28.9\",\"major\":\"1\",\"minor\":\"28\",\"platform\":\"linux/arm64\"}");

        Map<String, Object> version = service.probe(connection);

        assertEquals("v1.28.9", version.get("gitVersion"));
        assertEquals("linux/arm64", version.get("platform"));
        assertEquals(List.of(KubernetesStubServer.path("/version")), stub.requests.stream().map(request -> request.path()).toList());
    }

    @Test
    void missingWorkloadsReportsWhatTheIdentityCannotFind() {
        stub.ok(DEPLOYMENT, KubernetesStubServer.deployment());

        assertEquals(List.of("ol-order-api"), service.missingWorkloads(connection, "test-ol",
                List.of("ol-gateway", "ol-order-api")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void workloadStatusReturnsOnlyPodsOwnedThroughTheReplicaSetChain() {
        stub.deploymentFixture();

        Map<String, Object> result = service.workloadStatus(connection, "test-ol", "ol-gateway", LIMITS);

        assertEquals("test-ol", result.get("namespace"));
        assertEquals("ol-gateway", result.get("workload"));
        Map<String, Object> deployment = (Map<String, Object>) result.get("deployment");
        assertEquals(3L, deployment.get("generation"));
        assertEquals(2L, deployment.get("replicas"));
        assertEquals(1L, deployment.get("readyReplicas"));
        assertEquals("RollingUpdate", deployment.get("strategy"));
        List<Map<String, Object>> conditions = (List<Map<String, Object>>) deployment.get("conditions");
        assertEquals(List.of("Available", "Progressing"), conditions.stream().map(item -> item.get("type")).toList());
        assertEquals("NewReplicaSetAvailable", conditions.get(1).get("reason"));
        assertEquals(2, result.get("podCount"));
        assertEquals(false, result.get("truncated"));

        List<Map<String, Object>> pods = (List<Map<String, Object>>) result.get("pods");
        // 新建的 Pod 在前；归属核对不了的 Pod（没有 owner、属于别的 Deployment）不返回
        assertEquals(List.of(POD, "ol-gateway-5b8c-xyz"), pods.stream().map(pod -> pod.get("name")).toList());
        assertEquals(true, pods.get(0).get("ready"));
        assertEquals(1L, pods.get(0).get("restarts"));
        assertEquals("node-a", pods.get(0).get("node"));
        List<Map<String, Object>> containers = (List<Map<String, Object>>) pods.get(0).get("containers");
        assertEquals(List.of("ol-gateway", "istio-proxy"), containers.stream().map(item -> item.get("name")).toList());
        assertEquals("ol-gateway:1.2.3", containers.get(0).get("image"));
        assertEquals("running", containers.get(0).get("state"));
        assertEquals("istio/proxyv2:1.19", containers.get(1).get("image"));
        assertEquals(1L, containers.get(1).get("restarts"));
        assertEquals(false, pods.get(1).get("ready"));
        assertEquals(3L, pods.get(1).get("restarts"));
        List<Map<String, Object>> crashing = (List<Map<String, Object>>) pods.get(1).get("containers");
        assertEquals("waiting", crashing.get(0).get("state"));
        assertEquals("CrashLoopBackOff", crashing.get(0).get("reason"));
        assertFalse(String.valueOf(result).contains(TOKEN), "结果里不能带令牌");
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventsAreNewestFirstAndCappedByTheProfile() {
        stub.deploymentFixture();
        stub.events("dep-uid-1",
                event("2026-12-25T02:00:00Z", "Normal", "ScalingReplicaSet", 1, "Deployment", "ol-gateway", "Scaled up replica set ol-gateway-7d9f to 1"),
                event("2026-12-25T02:05:00Z", "Normal", "SuccessfulCreate", 2, "Pod", POD, "Created pod " + POD));
        stub.events("pod-uid-7d9f",
                event("2026-12-25T02:06:00Z", "Warning", "BackOff", 7, "Pod", POD, "Back-off restarting failed container"),
                event("2026-12-25T01:59:00Z", "Normal", "Scheduled", 1, "Pod", POD, "Successfully assigned test-ol/" + POD + " to node-a"),
                event("2026-12-25T02:07:00Z", "Normal", "Pulled", 1, "Pod", POD, "Container image already present"));
        stub.events("pod-uid-5b8c");

        Map<String, Object> result = service.events(connection, "test-ol", "ol-gateway", null,
                new KubernetesDiagnosticService.Limits(200, 10, 65536, 3));

        List<Map<String, Object>> events = (List<Map<String, Object>>) result.get("events");
        assertEquals(List.of("Pulled", "BackOff", "SuccessfulCreate"), events.stream().map(item -> item.get("reason")).toList());
        assertEquals("Warning", events.get(1).get("type"));
        assertEquals(7L, events.get(1).get("count"));
        assertEquals("Pod/" + POD, events.get(1).get("object"));
        assertEquals(true, result.get("truncated"));
        assertNull(result.get("podRef"));
        // 只问这个 Deployment 和它自己的 Pod，不扫整个命名空间
        assertEquals(List.of("dep-uid-1", "pod-uid-7d9f", "pod-uid-5b8c"), stub.requestsContaining("/events").stream()
                .map(request -> request.path().substring(request.path().indexOf("%3D") + 3)).toList());
    }

    @Test
    void eventsOfOnePodOnlyReadThatPodAndItsDeployment() {
        stub.ownedPodFixture(POD, "ol-gateway");
        stub.events("dep-uid-1");
        stub.events("pod-uid-pod",
                event("2026-12-25T02:06:00Z", "Warning", "BackOff", 7, "Pod", POD, "Back-off restarting failed container"));

        Map<String, Object> result = service.events(connection, "test-ol", "ol-gateway", POD, LIMITS);

        assertEquals(POD, result.get("podRef"));
        assertEquals(false, result.get("truncated"));
        assertEquals(List.of("dep-uid-1", "pod-uid-pod"), stub.requestsContaining("/events").stream()
                .map(request -> request.path().substring(request.path().indexOf("%3D") + 3)).toList());
        assertTrue(stub.requestsContaining("labelSelector").isEmpty(), "指定了 Pod 就不再列整个工作负载的 Pod");
    }

    @Test
    void podLogsMaskSecretsAndDefaultToTheOnlyContainer() {
        stub.ownedPodFixture(POD, "ol-gateway");
        stub.text(KubernetesStubServer.defaultLogPath(POD, "ol-gateway"), 200,
                "2026-12-25T02:00:00Z password=hunter2 user=bob\n2026-12-25T02:00:01Z Authorization: Bearer abc.def.ghi\n");

        Map<String, Object> result = service.podLogs(connection, "test-ol", "ol-gateway", POD, null, false, null, null, LIMITS);

        String content = String.valueOf(result.get("content"));
        assertFalse(content.contains("hunter2"), "日志里的口令要脱敏");
        assertFalse(content.contains("abc.def.ghi"), "日志里的令牌要脱敏");
        assertTrue(content.contains("user=bob"));
        assertEquals("ol-gateway", result.get("container"), "单容器 Pod 不传 container 时取唯一的容器");
        assertEquals(false, result.get("truncated"));
        assertEquals(false, result.get("previous"));
        assertEquals(false, result.get("previousAvailable"));
    }

    @Test
    void podLogsRequireAContainerWhenThePodHasSeveral() {
        stub.ownedPodFixture(POD, "ol-gateway", "istio-proxy");

        IllegalArgumentException omitted = assertThrows(IllegalArgumentException.class, () -> service.podLogs(connection,
                "test-ol", "ol-gateway", POD, null, false, null, null, LIMITS));
        assertEquals("Pod 有多个容器，请指定 container：ol-gateway、istio-proxy", omitted.getMessage());
        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class, () -> service.podLogs(connection,
                "test-ol", "ol-gateway", POD, "sidecar", false, null, null, LIMITS));
        assertEquals("容器不属于该 Pod：sidecar", unknown.getMessage());
        assertTrue(stub.requestsContaining("/log?").isEmpty(), "不该去读日志");
    }

    @Test
    void podLogsRefusePodsOutsideTheWorkloadBeforeReadingLogs() {
        stub.foreignPodFixture("other-app-1111");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> service.podLogs(connection,
                "test-ol", "ol-gateway", "other-app-1111", "app", false, null, null, LIMITS));

        assertEquals("Pod 不属于该工作负载，或已被替换，请重新获取状态", ex.getMessage());
        assertTrue(stub.requestsContaining("/log?").isEmpty(), "不属于该工作负载的 Pod 不读日志");
    }

    @Test
    void podLogsExplainMissingPreviousInstanceAndContainerThatIsNotStarted() {
        stub.ownedPodFixture(POD, "ol-gateway");
        stub.text(KubernetesStubServer.defaultLogPath(POD, "ol-gateway") + "&previous=true", 404,
                "{\"kind\":\"Status\",\"reason\":\"NotFound\",\"message\":\"previous terminated container ol-gateway not found in pod test-ol/" + POD + "\"}");
        stub.text(KubernetesStubServer.path(API + "/pods/" + POD + "/log?container=ol-gateway&timestamps=true&tailLines=50&sinceSeconds=900"),
                400, "{\"kind\":\"Status\",\"reason\":\"BadRequest\",\"message\":\"container \\\"ol-gateway\\\" in pod \\\"" + POD
                        + "\\\" is waiting to start: ContainerCreating\"}");

        Map<String, Object> previous = service.podLogs(connection, "test-ol", "ol-gateway", POD,
                "ol-gateway", true, null, null, LIMITS);
        assertEquals("", previous.get("content"));
        assertEquals(false, previous.get("previousAvailable"));

        Map<String, Object> waiting = service.podLogs(connection, "test-ol", "ol-gateway", POD,
                "ol-gateway", false, 50, null, LIMITS);
        assertEquals(false, waiting.get("available"));
        assertEquals("container \"ol-gateway\" in pod \"" + POD + "\" is waiting to start: ContainerCreating", waiting.get("reason"));
    }

    @Test
    void requestSizeIsBoundedByTheProfile() {
        stub.ownedPodFixture(POD, "ol-gateway");
        // 行数与时间窗口收敛到上限：tailLines=1000、sinceSeconds=1800
        stub.text(KubernetesStubServer.path(API + "/pods/" + POD + "/log?container=ol-gateway&timestamps=true&tailLines=1000&sinceSeconds=1800"),
                200, "x".repeat(300 * 1024));

        Map<String, Object> result = service.podLogs(connection, "test-ol", "ol-gateway", POD, "ol-gateway", false, 5000, 7200,
                new KubernetesDiagnosticService.Limits(1000, 30, 256 * 1024, 50));

        assertEquals(256 * 1024, String.valueOf(result.get("content")).length(), "字节数按 profile 截断");
        assertEquals(true, result.get("truncated"));
        IllegalArgumentException nonPositive = assertThrows(IllegalArgumentException.class, () -> service.podLogs(connection,
                "test-ol", "ol-gateway", POD, "ol-gateway", false, 0, null, LIMITS));
        assertEquals("参数必须大于 0", nonPositive.getMessage());
    }

    @Test
    void translatesApiAndNetworkFailuresIntoActionableMessages() {
        stub.json(KubernetesStubServer.path(DEPLOYMENT), 403,
                "{\"kind\":\"Status\",\"reason\":\"Forbidden\",\"message\":\"deployments is forbidden\"}");
        IllegalArgumentException forbidden = assertThrows(IllegalArgumentException.class,
                () -> service.workloadStatus(connection, "test-ol", "ol-gateway", LIMITS));
        assertEquals("只读身份无权执行该读取（HTTP 403：Forbidden）", forbidden.getMessage());

        stub.json(KubernetesStubServer.path(DEPLOYMENT), 404, "{\"kind\":\"Status\",\"reason\":\"NotFound\"}");
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> service.workloadStatus(connection, "test-ol", "ol-gateway", LIMITS));
        assertEquals("对象不存在或只读身份无权读取", missing.getMessage());

        KubernetesConnection elsewhere = new KubernetesConnection("https://127.0.0.1:1", null, TOKEN);
        IllegalArgumentException unreachable = assertThrows(IllegalArgumentException.class,
                () -> service.workloadStatus(elsewhere, "test-ol", "ol-gateway", LIMITS));
        assertEquals("无法连接 K8s API，请核对地址与网络", unreachable.getMessage());
    }

    /** 联调里碰到：按手册的节点 IP 登记入口，Rancher 自动生成的证书里没有这个 IP，JDK 只认 SAN 里的 iPAddress 项。 */
    @Test
    void addressMissingFromCertificateTellsTheOperatorToCheckTheAddressNotOnlyTheCertificate() {
        var mismatch = new javax.net.ssl.SSLHandshakeException("No subject alternative names matching IP address 10.10.116.202 found");
        mismatch.initCause(new java.security.cert.CertificateException("No subject alternative names matching IP address 10.10.116.202 found"));
        String message = KubernetesDiagnosticService.translate(mismatch).getMessage();
        assertTrue(message.contains("入口地址不在证书里"), message);
        assertFalse(message.contains("10.10.116.202"), "提示不回显 JDK 的原文");
        assertTrue(KubernetesDiagnosticService.translate(new javax.net.ssl.SSLHandshakeException("PKIX path building failed"))
                .getMessage().contains("请核对 CA 证书"));
    }

    @Test
    void rejectsNamesThatWouldChangeTheRequestPath() {
        for (String[] bad : new String[][]{{"Test_OL", "ol-gateway"}, {"test-ol", "../../secrets"},
                {"test-ol", "ol gateway"}, {"test-ol", "ol-gateway?x=1"}}) {
            assertThrows(IllegalArgumentException.class,
                    () -> service.workloadStatus(connection, bad[0], bad[1], LIMITS), bad[0] + "/" + bad[1]);
        }
        assertTrue(stub.requests.isEmpty(), "非法名称不应该发出请求");
    }

    @Test
    void limitsEachClusterToEightConcurrentCallsAndReleasesTheSlotAfterwards() throws Exception {
        CountDownLatch arrived = new CountDownLatch(8);
        CountDownLatch release = new CountDownLatch(1);
        stub.handler(KubernetesStubServer.path(DEPLOYMENT), recorded -> {
            arrived.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return KubernetesStubServer.Reply.json(200,
                    "{\"metadata\":{\"name\":\"ol-gateway\",\"uid\":\"dep-uid-1\"},\"spec\":{\"replicas\":1,\"selector\":{}},\"status\":{}}");
        });
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Map<String, Object>>> inFlight = new ArrayList<>();
            for (int index = 0; index < 8; index++) {
                inFlight.add(pool.submit(() -> service.workloadStatus(connection, "test-ol", "ol-gateway", LIMITS)));
            }
            assertTrue(arrived.await(10, TimeUnit.SECONDS), "8 个调用应该都到达集群");
            assertThrows(KubernetesBusyException.class,
                    () -> service.workloadStatus(connection, "test-ol", "ol-gateway", LIMITS));

            release.countDown();
            for (Future<Map<String, Object>> future : inFlight) {
                assertEquals("ol-gateway", future.get(10, TimeUnit.SECONDS).get("workload"));
            }
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertEquals(8, stub.requestsTo(DEPLOYMENT).size(), "被限流的调用不访问集群");

        // 名额用完要还回来：之后的调用照常
        assertEquals("ol-gateway", service.workloadStatus(connection, "test-ol", "ol-gateway", LIMITS).get("workload"));
        assertEquals(9, stub.requestsTo(DEPLOYMENT).size());
    }

    @Test
    void auditRecordsCallsWithoutTheTokenOrTheLogContent() throws Exception {
        stub.ownedPodFixture(POD, "ol-gateway");
        stub.text(KubernetesStubServer.defaultLogPath(POD, "ol-gateway"), 200, "password=hunter2\n");

        service.podLogs(connection, "test-ol", "ol-gateway", POD, null, false, null, null, LIMITS);
        assertThrows(IllegalArgumentException.class,
                () -> service.workloadStatus(connection, "test-ol", "ol-order-api", LIMITS));

        List<String> lines = Files.readAllLines(auditLog, StandardCharsets.UTF_8);
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).contains("\"tool\":\"k8s_pod_logs\"") && lines.get(0).contains("\"status\":\"SUCCEEDED\"")
                && lines.get(0).contains("\"pod\":\"" + POD + "\""), lines.get(0));
        assertTrue(lines.get(1).contains("\"tool\":\"k8s_workload_status\"") && lines.get(1).contains("\"status\":\"FAILED\"")
                && lines.get(1).contains("对象不存在或只读身份无权读取"), lines.get(1));
        assertTrue(lines.get(1).contains("\"resourceType\":\"KUBERNETES\"") && lines.get(1).contains("\"maxLines\":200"));
        String audit = String.join("\n", lines);
        assertFalse(audit.contains(TOKEN), "审计不记令牌");
        assertFalse(audit.contains("hunter2"), "审计不记日志内容");
    }
}
