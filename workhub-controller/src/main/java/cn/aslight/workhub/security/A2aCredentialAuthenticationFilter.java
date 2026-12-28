package cn.aslight.workhub.security;

import cn.aslight.workhub.model.collaboration.A2a.Caller;
import cn.aslight.workhub.service.collaboration.A2aProperties;
import cn.aslight.workhub.service.collaboration.A2aProtocol;
import cn.aslight.workhub.service.collaboration.A2aProtocol.Rejected;
import cn.aslight.workhub.service.collaboration.A2aServices;
import cn.aslight.workhub.service.collaboration.A2aTraffic;
import cn.aslight.workhub.service.collaboration.CollaborationSwitches;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Semaphore;

/**
 * REQ-79894896：A2A 对外入口的凭据过滤器。挂在门户的 JWT 过滤器之后，只处理 /a2a/**。
 * <ul>
 *   <li>入口开关关闭时一律 404；来源地址不在白名单时 403；入口并发满时 429。</li>
 *   <li>卡片接口公开；其余接口校验 {@code wh_a2a_} 凭据，按凭据限并发与速率，再把调用方写进安全上下文。</li>
 *   <li>不通过的请求返回协议格式的错误体，不是门户的 ApiResponse。</li>
 * </ul>
 */
@Component
public class A2aCredentialAuthenticationFilter extends OncePerRequestFilter {
    public static final String ROOT = "/a2a/";
    public static final String ROLE = "ROLE_A2A";
    static final String CARD = "/.well-known/agent-card.json";

    private final A2aServices services;
    private final A2aTraffic traffic;
    private final A2aProperties properties;
    private final CollaborationSwitches switches;
    private final A2aAuditLogger audit;
    private final ObjectMapper json;
    private final Semaphore entry;

    @org.springframework.beans.factory.annotation.Autowired
    public A2aCredentialAuthenticationFilter(A2aServices services, A2aTraffic traffic, A2aProperties properties,
                                             CollaborationSwitches switches, ObjectMapper json) {
        this(services, traffic, properties, switches, A2aAuditLogger.create(), json);
    }

    /** 显式指定审计日志与 JSON 序列化；测试里不往运行目录写文件。 */
    public A2aCredentialAuthenticationFilter(A2aServices services, A2aTraffic traffic, A2aProperties properties,
                                      CollaborationSwitches switches, A2aAuditLogger audit, ObjectMapper json) {
        this.services = services;
        this.traffic = traffic;
        this.properties = properties;
        this.switches = switches;
        this.audit = audit;
        this.json = json;
        this.entry = new Semaphore(properties.entryConcurrency(), true);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(ROOT);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long started = System.nanoTime();
        String method = request.getMethod();
        String credential = null;
        String reason = null;
        boolean refused = false;
        var capturing = new Capturing(response);
        try {
            // 入口开关关闭时 /a2a/** 一律 404，不区分服务是否存在。
            refused = true;
            if (!properties.a2aPublicOpen(switches)) throw A2aProtocol.serviceNotFound();
            if (!properties.allowsSource(request.getRemoteAddr())) throw A2aProtocol.forbidden();
            if (!entry.tryAcquire()) throw A2aProtocol.rateLimited();
            refused = false;
            A2aPermit permit = new A2aPermit(entry);
            request.setAttribute(A2aPermit.ATTRIBUTE, permit);
            try {
                if (isCard(method, request.getRequestURI())) {
                    chain.doFilter(request, capturing);
                    return;
                }
                String header = request.getHeader("Authorization");
                refused = true;
                if (header == null || !header.startsWith("Bearer ")) throw A2aProtocol.unauthenticated();
                Caller caller = services.authenticate(header.substring(7).strip());
                refused = false;
                credential = caller.name();
                try (var ticket = traffic.enter(caller.credentialId())) {
                    var authentication = UsernamePasswordAuthenticationToken.authenticated(caller, null,
                            List.of(new SimpleGrantedAuthority(ROLE)));
                    authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                    var context = SecurityContextHolder.createEmptyContext();
                    context.setAuthentication(authentication);
                    SecurityContextHolder.setContext(context);
                    try {
                        chain.doFilter(request, capturing);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                }
            } finally {
                permit.close();
            }
        } catch (Rejected rejected) {
            reason = rejected.reason;
            write(capturing, A2aProtocol.body(rejected), rejected.http);
        } catch (RuntimeException ex) {
            // 入口自身的意外失败按暂不可用回给调用方，细节只进日志。
            reason = "UNAVAILABLE";
            refused = true;
            write(capturing, A2aProtocol.body(A2aProtocol.unavailable()), 503);
            logger.warn("A2A entry failed. path=" + request.getRequestURI() + " errorType=" + ex.getClass().getSimpleName());
        } finally {
            audit.record(credential, serviceCode(request.getRequestURI()), method, operation(method, request.getRequestURI()),
                    capturing.status(), (System.nanoTime() - started) / 1_000_000, request.getRemoteAddr(), reason, refused);
        }
    }

    private void write(HttpServletResponse response, Object body, int status) throws IOException {
        if (response.isCommitted()) return;
        response.setStatus(status);
        response.setContentType(A2aProtocol.CONTENT_TYPE);
        response.getOutputStream().write(A2aProtocol.utf8(json, body));
    }

    private static boolean isCard(String method, String uri) {
        return "GET".equals(method) && CARD.equals(rest(uri));
    }

    private static String rest(String uri) {
        int start = uri.indexOf('/', ROOT.length());
        return start < 0 ? "" : uri.substring(start);
    }

    /** 审计里的操作名，由方法与路径推出，不解析报文。 */
    static String operation(String method, String uri) {
        String rest = rest(uri);
        if (CARD.equals(rest)) return "agent-card";
        if ("/message:send".equals(rest)) return "message:send";
        if ("/tasks".equals(rest)) return "tasks.list";
        if (rest.startsWith("/tasks/")) return rest.endsWith(":cancel") ? "tasks.cancel" : "tasks.get";
        return "other";
    }

    static String serviceCode(String uri) {
        if (!uri.startsWith(ROOT)) return null;
        int end = uri.indexOf('/', ROOT.length());
        return end < 0 ? uri.substring(ROOT.length()) : uri.substring(ROOT.length(), end);
    }

    /** 记下入口最终写出的状态码，供审计使用。 */
    static final class Capturing extends HttpServletResponseWrapper {
        private int status = 200;

        Capturing(HttpServletResponse response) { super(response); }

        int status() { return status; }

        @Override public void setStatus(int sc) {
            super.setStatus(sc);
            status = sc;
        }

        @Override public void sendError(int sc) throws IOException {
            super.sendError(sc);
            status = sc;
        }

        @Override public void sendError(int sc, String msg) throws IOException {
            super.sendError(sc, msg);
            status = sc;
        }
    }
}
