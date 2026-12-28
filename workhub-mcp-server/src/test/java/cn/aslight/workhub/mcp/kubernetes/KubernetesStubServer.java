package cn.aslight.workhub.mcp.kubernetes;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * 测试用的 K8s API 桩：本地 HTTPS，证书是 resources 里一次性的自签证书（口令 changeit，只用于测试）。
 * 调用方要么登记「路径 → 响应」，要么登记按路径前缀的处理器；没登记的路径回 404 的 Status 对象。
 * 固定用命名空间 test-ol、Deployment ol-gateway（uid dep-uid-1）。
 */
final class KubernetesStubServer implements AutoCloseable {

    private static final char[] PASSWORD = "changeit".toCharArray();
    static final String TOKEN = "stub-read-only-token";
    /** 模拟 Rancher 代理入口下的集群路径。 */
    static final String CLUSTER_PATH = "/k8s/clusters/c-1";
    static final String API = "/api/v1/namespaces/test-ol";
    static final String APPS = "/apis/apps/v1/namespaces/test-ol";
    static final String DEPLOYMENT = APPS + "/deployments/ol-gateway";

    private final HttpsServer server;
    private final ExecutorService executor;
    private final String baseUrl;
    private final Map<String, Reply> routes = new ConcurrentHashMap<>();
    private final Map<String, Function<Recorded, Reply>> prefixes = new ConcurrentHashMap<>();
    final List<Recorded> requests = new CopyOnWriteArrayList<>();

    KubernetesStubServer() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = KubernetesStubServer.class.getResourceAsStream("/k8s-stub-keystore.p12")) {
            keyStore.load(in, PASSWORD);
        }
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keyStore, PASSWORD);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(keyManagers.getKeyManagers(), null, null);
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ssl));
        server.createContext("/", this::handle);
        // 默认执行器只有一个线程，阻塞的处理器会让后面的请求排队；并发与超时用例需要能同时处理
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.start();
        baseUrl = "https://127.0.0.1:" + server.getAddress().getPort();
    }

    static String caCertPem() throws IOException {
        try (InputStream in = KubernetesStubServer.class.getResourceAsStream("/k8s-stub-ca.pem")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 带 CA 的连接：只信任桩服务器的证书。 */
    KubernetesConnection connection() throws IOException {
        return connection(caCertPem());
    }

    KubernetesConnection connection(String caCertPem) {
        return new KubernetesConnection(baseUrl + CLUSTER_PATH, caCertPem, TOKEN);
    }

    /** 集群路径之外的地址，用来证明调用方不跟随重定向。 */
    String url(String path) {
        return baseUrl + path;
    }

    /** 集群路径下的完整请求路径。 */
    static String path(String apiPath) {
        return CLUSTER_PATH + apiPath;
    }

    void json(String pathAndQuery, int status, String body) {
        routes.put(pathAndQuery, Reply.json(status, body));
    }

    void ok(String apiPath, String body) {
        json(path(apiPath), 200, body);
    }

    void text(String pathAndQuery, int status, String body) {
        routes.put(pathAndQuery, new Reply(status, "text/plain", body.getBytes(StandardCharsets.UTF_8), null));
    }

    void handler(String pathPrefix, Function<Recorded, Reply> handler) {
        prefixes.put(pathPrefix, handler);
    }

    List<Recorded> requestsTo(String apiPath) {
        return requests.stream().filter(request -> request.path().equals(path(apiPath))).toList();
    }

    List<Recorded> requestsContaining(String fragment) {
        return requests.stream().filter(request -> request.path().contains(fragment)).toList();
    }

    // ================= 夹具 =================

    /** 两个副本、一个就绪的 ol-gateway。 */
    static String deployment() {
        return """
                {"metadata":{"name":"ol-gateway","uid":"dep-uid-1","generation":3},
                 "spec":{"replicas":2,"selector":{"matchLabels":{"app":"ol-gateway"}},"strategy":{"type":"RollingUpdate"}},
                 "status":{"observedGeneration":3,"replicas":2,"readyReplicas":1,"updatedReplicas":2,"availableReplicas":1,
                   "conditions":[
                     {"type":"Available","status":"True","reason":"MinimumReplicasAvailable","lastUpdateTime":"2026-12-25T01:00:00Z","message":"Deployment has minimum availability."},
                     {"type":"Progressing","status":"True","reason":"NewReplicaSetAvailable","lastUpdateTime":"2026-12-25T01:05:00Z","message":"ReplicaSet has successfully progressed."}]}}
                """;
    }

    static String replicaSet(String name, String deploymentUid) {
        return "{\"metadata\":{\"name\":\"" + name + "\",\"uid\":\"rs-uid-" + name + "\",\"ownerReferences\":"
                + "[{\"kind\":\"Deployment\",\"name\":\"ol-gateway\",\"uid\":\"" + deploymentUid + "\",\"controller\":true}]}}";
    }

    static String event(String time, String type, String reason, int count, String kind, String name, String message) {
        return "{\"lastTimestamp\":\"" + time + "\",\"type\":\"" + type + "\",\"reason\":\"" + reason + "\",\"count\":" + count
                + ",\"involvedObject\":{\"kind\":\"" + kind + "\",\"name\":\"" + name + "\"},\"message\":\"" + message + "\"}";
    }

    /** ol-gateway 的 Deployment，按标签能查到四个 Pod：两个归属核对得上、一个属于别的 Deployment、一个没有 owner。 */
    void deploymentFixture() {
        ok(DEPLOYMENT, deployment());
        json(path(API + "/pods?labelSelector=app%3Dol-gateway"), 200, """
                {"items":[
                  {"metadata":{"name":"ol-gateway-7d9f-abcde","uid":"pod-uid-7d9f","creationTimestamp":"2026-12-25T02:00:00Z","nodeName":"node-a",
                               "ownerReferences":[{"kind":"ReplicaSet","name":"ol-gateway-7d9f","controller":true}]},
                   "status":{"phase":"Running","conditions":[{"type":"Ready","status":"True"}],
                     "containerStatuses":[
                       {"name":"ol-gateway","image":"ol-gateway:1.2.3","ready":true,"restartCount":0,"state":{"running":{"startedAt":"2026-12-25T02:00:05Z"}}},
                       {"name":"istio-proxy","image":"istio/proxyv2:1.19","ready":true,"restartCount":1,"state":{"running":{"startedAt":"2026-12-25T02:00:04Z"}}}]}},
                  {"metadata":{"name":"ol-gateway-5b8c-xyz","uid":"pod-uid-5b8c","creationTimestamp":"2026-12-24T02:00:00Z",
                               "ownerReferences":[{"kind":"ReplicaSet","name":"ol-gateway-5b8c","controller":true}]},
                   "status":{"phase":"Running","conditions":[{"type":"Ready","status":"False"}],
                     "containerStatuses":[
                       {"name":"ol-gateway","image":"ol-gateway:1.2.2","ready":false,"restartCount":3,
                        "state":{"waiting":{"reason":"CrashLoopBackOff"}}}]}},
                  {"metadata":{"name":"other-app-1111","uid":"pod-uid-other","creationTimestamp":"2026-12-25T03:00:00Z",
                               "ownerReferences":[{"kind":"ReplicaSet","name":"other-rs","controller":true}]},
                   "status":{"phase":"Running"}},
                  {"metadata":{"name":"ol-gateway-9aaa-orphan","uid":"pod-uid-orphan","creationTimestamp":"2026-12-25T04:00:00Z"},
                   "status":{"phase":"Running"}}]}
                """);
        ok(APPS + "/replicasets/ol-gateway-7d9f", replicaSet("ol-gateway-7d9f", "dep-uid-1"));
        ok(APPS + "/replicasets/ol-gateway-5b8c", replicaSet("ol-gateway-5b8c", "dep-uid-1"));
        ok(APPS + "/replicasets/other-rs", replicaSet("other-rs", "dep-uid-2"));
    }

    /** 按名字能取到一个属于 ol-gateway 的 Pod（uid pod-uid-pod）；containers 是 Pod 里声明的容器名。 */
    void ownedPodFixture(String podName, String... containers) {
        ok(DEPLOYMENT, deployment());
        StringBuilder specs = new StringBuilder();
        for (String container : containers) {
            specs.append(specs.isEmpty() ? "" : ",").append("{\"name\":\"").append(container).append("\"}");
        }
        ok(API + "/pods/" + podName, "{\"metadata\":{\"name\":\"" + podName + "\",\"uid\":\"pod-uid-pod\",\"creationTimestamp\":\"2026-12-25T02:00:00Z\","
                + "\"ownerReferences\":[{\"kind\":\"ReplicaSet\",\"name\":\"rs-of-" + podName + "\",\"controller\":true}]},"
                + "\"spec\":{\"containers\":[" + specs + "]},\"status\":{\"phase\":\"Running\"}}");
        ok(APPS + "/replicasets/rs-of-" + podName, replicaSet("rs-of-" + podName, "dep-uid-1"));
    }

    /** 不属于 ol-gateway 的 Pod：它属于另一个 Deployment。 */
    void foreignPodFixture(String podName) {
        ok(DEPLOYMENT, deployment());
        ok(API + "/pods/" + podName, "{\"metadata\":{\"name\":\"" + podName + "\",\"uid\":\"pod-uid-other\","
                + "\"ownerReferences\":[{\"kind\":\"ReplicaSet\",\"name\":\"other-rs\",\"controller\":true}]},"
                + "\"spec\":{\"containers\":[{\"name\":\"app\"}]},\"status\":{\"phase\":\"Running\"}}");
        ok(APPS + "/replicasets/other-rs", replicaSet("other-rs", "dep-uid-2"));
    }

    /** 对一个对象 uid 的事件查询。 */
    void events(String uid, String... events) {
        json(path(API + "/events?fieldSelector=involvedObject.uid%3D" + uid), 200, "{\"items\":[" + String.join(",", events) + "]}");
    }

    /** ol-gateway-7d9f-abcde 默认参数的容器日志请求路径。 */
    static String defaultLogPath(String podName, String container) {
        return path(API + "/pods/" + podName + "/log?container=" + container + "&timestamps=true&tailLines=200&sinceSeconds=900");
    }

    // ================= 分发 =================

    private void handle(HttpExchange exchange) throws IOException {
        Recorded recorded = new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                exchange.getRequestHeaders().getFirst("Authorization"));
        requests.add(recorded);
        Reply reply = routes.get(recorded.path());
        if (reply == null) {
            for (Map.Entry<String, Function<Recorded, Reply>> entry : prefixes.entrySet()) {
                if (recorded.path().startsWith(entry.getKey())) {
                    reply = entry.getValue().apply(recorded);
                    break;
                }
            }
        }
        if (reply == null) {
            reply = Reply.json(404, "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\",\"reason\":\"NotFound\","
                    + "\"message\":\"the server could not find the requested resource\",\"code\":404}");
        }
        exchange.getResponseHeaders().set("Content-Type", reply.contentType);
        if (reply.location != null) {
            exchange.getResponseHeaders().set("Location", reply.location);
        }
        byte[] body = reply.body;
        try {
            exchange.sendResponseHeaders(reply.status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
        } catch (IOException ignored) {
            // 调用方超时或主动取消（例如响应超过上限）时会断开，这是用例里预期的
        }
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    record Recorded(String method, String path, String authorization) {
    }

    record Reply(int status, String contentType, byte[] body, String location) {
        static Reply json(int status, String body) {
            return new Reply(status, "application/json", body.getBytes(StandardCharsets.UTF_8), null);
        }

        static Reply redirect(String location) {
            return new Reply(302, "text/plain", new byte[0], location);
        }
    }
}
