package cn.aslight.workhub.mcp.kubernetes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * K8s API 的只读客户端：只发 GET，只访问登记的基础地址，不跟随重定向。
 * 给了 CA 证书就只信任该证书，否则用运行环境的默认信任库。
 */
public final class KubernetesApiClient implements AutoCloseable {
    static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Set<Integer> RETRYABLE_STATUS = Set.of(429, 500, 502, 503, 504);
    private static final int MAX_ERROR_CHARS = 300;

    private final HttpClient http;
    private final String baseUrl;
    private final String token;
    private final Duration timeout;
    private final ObjectMapper json;

    public KubernetesApiClient(KubernetesConnection connection, Duration timeout, ObjectMapper json) throws IOException {
        this.baseUrl = connection.apiBaseUrl();
        this.token = connection.token().trim();
        this.timeout = timeout;
        this.json = json;
        this.http = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .sslContext(sslContext(connection.caCertPem()))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** 查询参数值按 UTF-8 编码。 */
    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** 读取并解析 JSON；非 2xx 抛出带状态码的异常。 */
    public JsonNode getJson(String path) throws IOException {
        HttpResponse<byte[]> response = get(path);
        if (response.statusCode() < 200 || response.statusCode() >= 300) throw failure(response.statusCode(), response.body());
        return json.readTree(response.body());
    }

    /** 读取文本（Pod 日志），最多保留 maxBytes 字节；超过时截断并标记。 */
    public LogText getText(String path, int maxBytes) throws IOException {
        HttpResponse<InputStream> response;
        try {
            response = http.send(request(path), HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpTimeoutException ex) {
            throw new HttpTimeoutException("K8s API 请求超时");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("K8s API 请求被中断");
        }
        try (InputStream body = response.body()) {
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw failure(response.statusCode(), body.readNBytes(4096));
            }
            byte[] buffer = new byte[maxBytes + 1];
            int total = 0;
            int read;
            while (total < buffer.length && (read = body.read(buffer, total, buffer.length - total)) != -1) {
                total += read;
            }
            boolean truncated = total > maxBytes;
            return new LogText(new String(buffer, 0, truncated ? maxBytes : total, StandardCharsets.UTF_8), truncated);
        }
    }

    private HttpResponse<byte[]> get(String path) throws IOException {
        IOException last = null;
        // 只对幂等 GET 的瞬时失败重试一次：连接异常、超时，以及 429 和部分 5xx
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                HttpResponse<byte[]> response = http.send(request(path), info -> new BoundedBody());
                if (attempt == 0 && RETRYABLE_STATUS.contains(response.statusCode())) continue;
                return response;
            } catch (HttpTimeoutException ex) {
                last = new HttpTimeoutException("K8s API 请求超时");
            } catch (IOException ex) {
                last = ex;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("K8s API 请求被中断");
            }
        }
        throw last == null ? new IOException("K8s API 请求失败") : last;
    }

    private HttpRequest request(String path) {
        return HttpRequest.newBuilder(URI.create(baseUrl + requirePath(path)))                .timeout(timeout)
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json")
                .GET()
                .build();
    }

    /** 路径只能是基础地址下的绝对路径，由本类拼接；不接受完整地址、片段或相对跳转。 */
    private static String requirePath(String path) {
        if (path == null || !path.startsWith("/") || path.startsWith("//") || path.contains("..") || path.contains("#")) {
            throw new IllegalArgumentException("K8s API 路径非法");
        }
        return path;
    }

    private KubernetesApiException failure(int status, byte[] body) {
        String reason = null;
        String detail = null;
        try {
            JsonNode error = json.readTree(body);
            reason = error.path("reason").asText(null);
            detail = error.path("message").asText(null);
        } catch (Exception ignored) {
            // 非 JSON 的错误响应只按状态码报告
        }
        return new KubernetesApiException(status, limit(reason), limit(detail));
    }

    private static String limit(String value) {
        return value == null || value.length() <= MAX_ERROR_CHARS ? value : value.substring(0, MAX_ERROR_CHARS);
    }

    @Override
    public void close() {
        http.shutdownNow();
    }

    private static SSLContext sslContext(String caCertPem) throws IOException {
        if (caCertPem == null || caCertPem.isBlank()) {
            try {
                return SSLContext.getDefault();
            } catch (Exception ex) {
                throw new IOException("无法初始化 TLS", ex);
            }
        }
        try {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            int index = 0;
            for (Certificate certificate : factory.generateCertificates(
                    new ByteArrayInputStream(caCertPem.getBytes(StandardCharsets.UTF_8)))) {
                store.setCertificateEntry("k8s-ca-" + index++, certificate);
            }
            if (index == 0) throw new IOException("K8s CA 证书无法解析");
            TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagerFactory.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trustManagerFactory.getTrustManagers(), null);
            return context;
        } catch (IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException("K8s CA 证书无法使用", ex);
        }
    }

    public record LogText(String text, boolean truncated) {
    }

    /** 响应体最多保留 2 MiB，超出即取消，避免异常日志把内存占满。 */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            value.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> chunks) {
            for (ByteBuffer chunk : chunks) {
                if (bytes.size() + chunk.remaining() > MAX_RESPONSE_BYTES) {
                    subscription.cancel();
                    result.completeExceptionally(new IOException("K8s API 响应超过 2 MiB 上限"));
                    return;
                }
                byte[] data = new byte[chunk.remaining()];
                chunk.get(data);
                bytes.writeBytes(data);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable failure) {
            result.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }
}
