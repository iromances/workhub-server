package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.model.collaboration.A2a;
import cn.aslight.workhub.model.collaboration.A2a.Caller;
import cn.aslight.workhub.model.collaboration.A2a.Task;
import cn.aslight.workhub.security.A2aPermit;
import cn.aslight.workhub.service.agent.A2aTasks;
import cn.aslight.workhub.service.collaboration.A2aProperties;
import cn.aslight.workhub.service.collaboration.A2aProtocol;
import cn.aslight.workhub.service.collaboration.A2aServices;
import cn.aslight.workhub.service.collaboration.CollaborationRules;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;

import static cn.aslight.workhub.model.collaboration.A2a.COMPLETED;
import static cn.aslight.workhub.model.collaboration.A2a.FAILED;
import static cn.aslight.workhub.model.collaboration.A2a.TEXT;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.BLOCKING_MAX_SECONDS;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.BODY_MAX;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.CONTENT_TYPE;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.ROOT;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.VERSION;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.contentType;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.forbidden;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.invalidRequest;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.requestRejected;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.taskState;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.tooLarge;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.unauthenticated;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.unsupported;
import static cn.aslight.workhub.service.collaboration.A2aProtocol.versionUnsupported;

/**
 * REQ-79894896：主端口上的 A2A 协议入口（HTTP+JSON 绑定）。
 * <ul>
 *   <li>路径由本类按原始路径解析，不依赖路径模式对冒号和点号的处理；不认识的路径或查询参数返回 501。</li>
 *   <li>版本头、内容类型与报文大小在这里校验；鉴权、限流与开关由凭据过滤器完成。</li>
 *   <li>错误体是 google.rpc.Status 形式，不是门户的 ApiResponse。</li>
 * </ul>
 */
@RestController
public class A2aProtocolController {
    private static final Logger log = LoggerFactory.getLogger(A2aProtocolController.class);
    private static final String CARD_PATH = "/.well-known/agent-card.json";
    private static final String SEND = "/message:send";
    private static final String TASKS = "/tasks";
    private static final String CANCEL_SUFFIX = ":cancel";
    private static final Set<String> LIST_PARAMETERS = Set.of("pageSize", "pageToken");
    private static final Set<String> NONE = Set.of();
    private static final Set<String> METHODS = Set.of("GET", "POST");
    private static final MediaType A2A_JSON = MediaType.parseMediaType(CONTENT_TYPE);

    private final A2aServices services;
    private final A2aTasks tasks;
    private final A2aProperties properties;
    private final ObjectMapper json;
    /** 同时阻塞等待的请求数上限；达到上限的请求一律立即返回。 */
    private final Semaphore waits;

    public A2aProtocolController(A2aServices services, A2aTasks tasks, A2aProperties properties, ObjectMapper json) {
        this.services = services;
        this.tasks = tasks;
        this.properties = properties;
        this.json = json;
        this.waits = new Semaphore(Math.max(1, properties.maxBlockingWaits()));
    }

    @RequestMapping(path = ROOT + "/**", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT,
            RequestMethod.PATCH, RequestMethod.DELETE, RequestMethod.HEAD, RequestMethod.OPTIONS})
    public ResponseEntity<byte[]> handle(HttpServletRequest request,
                                         @AuthenticationPrincipal(errorOnInvalidType = false) Caller caller) throws IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String method = request.getMethod();
        requireVersion(request);
        if (!path.startsWith(ROOT + "/")) throw unsupported();
        String tail = path.substring(ROOT.length() + 1);
        int slash = tail.indexOf('/');
        String code = slash < 0 ? tail : tail.substring(0, slash);
        String rest = slash < 0 ? "" : tail.substring(slash);
        if (CARD_PATH.equals(rest)) {
            // 卡片公开，不需要凭据；服务不存在、未启用或入口开关关闭时都是 404。
            only(method, "GET");
            onlyParameters(request, NONE);
            return ok(services.card(services.enabledService(code), properties.baseUrl(request)));
        }
        if (!METHODS.contains(method)) throw requestRejected();
        if (caller == null) throw unauthenticated();
        var service = services.enabledService(code);
        if (!caller.serviceIds().contains(service.id())) throw forbidden();
        if (SEND.equals(rest)) {
            only(method, "POST");
            onlyParameters(request, NONE);
            requireJson(request);
            JsonNode body = body(request);
            A2a.Task task = tasks.accept(caller, service, body);
            return ok(Map.of("task", taskJson(awaitEnd(task, service, request, body))));
        }
        if (TASKS.equals(rest)) {
            only(method, "GET");
            onlyParameters(request, LIST_PARAMETERS);
            return ok(list(caller, service, request));
        }
        if (rest.startsWith(TASKS + "/") && rest.length() > TASKS.length() + 1) {
            String target = rest.substring(TASKS.length() + 1);
            if (target.indexOf('/') >= 0 || target.isBlank()) throw unsupported();
            if (target.endsWith(CANCEL_SUFFIX)) {
                only(method, "POST");
                onlyParameters(request, NONE);
                requireJson(request);
                emptyBody(request);
                return ok(taskJson(tasks.cancel(caller, service, target.substring(0, target.length() - CANCEL_SUFFIX.length()))));
            }
            only(method, "GET");
            onlyParameters(request, NONE);
            return ok(taskJson(tasks.current(tasks.visible(caller, service, target, false))));
        }
        throw unsupported();
    }

    /** 阻塞模式：缺省或 returnImmediately=false 时最多等待服务的阻塞时限，期间每秒读一次任务状态。 */
    private Task awaitEnd(Task task, A2a.Service service, HttpServletRequest request, JsonNode body) {
        JsonNode immediate = body.path("configuration").path("returnImmediately");
        Task current = tasks.current(task);
        if (current.terminal() || immediate.isBoolean() && immediate.asBoolean()) return current;
        // 同时等待的请求数达到上限时一律立即返回，不占住入口。
        if (!waits.tryAcquire()) return current;
        try {
            // 等待期间先把入口的并发名额还回去，入口不被等待中的请求占满。
            if (request.getAttribute(A2aPermit.ATTRIBUTE) instanceof A2aPermit permit) permit.close();
            long deadline = System.nanoTime() + Math.min(service.blockingWaitSeconds(), BLOCKING_MAX_SECONDS) * 1_000_000_000L;
            while (System.nanoTime() < deadline) {
                Thread.sleep(1_000);
                current = tasks.current(tasks.read(task.id()));
                if (current.terminal()) break;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            waits.release();
        }
        return current;
    }

    private Map<String, Object> list(Caller caller, A2a.Service service, HttpServletRequest request) {
        int pageSize = 20;
        String size = request.getParameter("pageSize");
        if (size != null) {
            try {
                pageSize = Integer.parseInt(size);
            } catch (NumberFormatException ex) {
                throw requestRejected();
            }
            if (pageSize < 1 || pageSize > 100) throw requestRejected();
        }
        String token = request.getParameter("pageToken");
        var page = tasks.page(caller, service, pageSize, token == null ? "" : token);
        List<Object> items = new ArrayList<>();
        page.tasks().forEach(task -> items.add(taskJson(task)));
        var out = new LinkedHashMap<String, Object>();
        out.put("tasks", items);
        out.put("totalSize", page.total());
        out.put("pageSize", pageSize);
        out.put("nextPageToken", page.nextPageToken());
        return out;
    }

    /** Task 对象：COMPLETED 恰好一个成果，FAILED 带原因代码；不返回 history，不返回错误详情。 */
    private Map<String, Object> taskJson(Task task) {
        Task current = tasks.current(task);
        var out = new LinkedHashMap<String, Object>();
        out.put("id", current.id());
        out.put("contextId", current.conversationId());
        out.put("status", Map.of("state", taskState(current.status())));
        if (COMPLETED.equals(current.status())) {
            Object part = TEXT.equals(current.mode()) ? Map.of("text", current.result())
                    : Map.of("data", json.readTree(current.result()));
            out.put("artifacts", List.of(Map.of("artifactId", current.id(), "parts", List.of(part))));
        }
        if (FAILED.equals(current.status())) out.put("metadata", Map.of("reason", current.errorReason()));
        return out;
    }

    private JsonNode body(HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > BODY_MAX) throw tooLarge();
        byte[] bytes;
        try (var in = request.getInputStream()) {
            bytes = in.readNBytes(BODY_MAX + 1);
        }
        if (bytes.length > BODY_MAX) throw tooLarge();
        if (bytes.length == 0) throw requestRejected();
        try {
            return json.readTree(new String(bytes, StandardCharsets.UTF_8));
        } catch (RuntimeException ex) {
            throw invalidRequest();
        }
    }

    /** 取消接口的请求体是空对象；为兼容不带请求体的客户端，也允许没有请求体。 */
    private void emptyBody(HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() <= 0) return;
        JsonNode body = body(request);
        if (!body.isObject() || !body.isEmpty()) throw requestRejected();
    }

    private void requireVersion(HttpServletRequest request) {
        String version = request.getHeader("A2A-Version");
        if (!VERSION.equals(version == null ? null : version.trim())) throw versionUnsupported();
    }

    /** POST 的 Content-Type 须精确为 application/a2a+json。 */
    private void requireJson(HttpServletRequest request) {
        String type = request.getContentType();
        if (type == null || !CONTENT_TYPE.equalsIgnoreCase(type.trim())) throw contentType();
    }

    private void only(String method, String expected) {
        if (!expected.equals(method)) throw requestRejected();
    }

    private void onlyParameters(HttpServletRequest request, Set<String> allowed) {
        for (String name : request.getParameterMap().keySet()) {
            if (!allowed.contains(name)) throw unsupported();
        }
    }

    /** 按 UTF-8 写出，Content-Type 精确为 application/a2a+json，不带字符集参数。 */
    private ResponseEntity<byte[]> ok(Object body) {
        return ResponseEntity.ok().contentType(A2A_JSON).body(utf8(json, body));
    }

    private static byte[] utf8(ObjectMapper json, Object body) { return A2aProtocol.utf8(json, body); }

    /** 协议格式的错误响应；意外的失败按暂不可用回给调用方，细节只进日志。 */
    @RestControllerAdvice(assignableTypes = A2aProtocolController.class)
    @Order(0)
    public static class Errors {
        private final ObjectMapper json;

        public Errors(ObjectMapper json) { this.json = json; }

        @ExceptionHandler(A2aProtocol.Rejected.class)
        public ResponseEntity<byte[]> rejected(A2aProtocol.Rejected ex) {
            return ResponseEntity.status(ex.http).contentType(A2A_JSON).body(utf8(json, A2aProtocol.body(ex)));
        }

        @ExceptionHandler(AccessDeniedException.class)
        public ResponseEntity<byte[]> denied() {
            return rejected(forbidden());
        }

        /** 报文或参数不合约：400，原因不外露细节。 */
        @ExceptionHandler({IllegalArgumentException.class, CollaborationRules.Rejected.class})
        public ResponseEntity<byte[]> invalid(IllegalArgumentException ex) {
            return rejected(requestRejected());
        }

        /** 平台自身的失败：503，可稍后重试；细节只进日志。 */
        @ExceptionHandler(Exception.class)
        public ResponseEntity<byte[]> unavailable(Exception ex) {
            log.warn("A2A protocol request failed. errorType={}", ex.getClass().getSimpleName());
            return rejected(A2aProtocol.unavailable());
        }
    }
}
