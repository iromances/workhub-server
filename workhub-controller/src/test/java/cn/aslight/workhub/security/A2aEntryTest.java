package cn.aslight.workhub.security;

import cn.aslight.workhub.controller.agent.A2aProtocolController;
import cn.aslight.workhub.model.collaboration.A2a.Caller;
import cn.aslight.workhub.model.collaboration.A2a.Service;
import cn.aslight.workhub.model.collaboration.A2a.Task;
import cn.aslight.workhub.service.agent.A2aTasks;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.collaboration.A2aProperties;
import cn.aslight.workhub.service.collaboration.A2aProtocol;
import cn.aslight.workhub.service.collaboration.A2aServices;
import cn.aslight.workhub.service.collaboration.A2aTraffic;
import cn.aslight.workhub.service.collaboration.CollaborationSwitches;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * REQ-79894896：主端口上的 A2A 对外入口。凭据过滤器与协议控制器一起挂在 MockMvc 上，
 * 任务服务与连接用替身，只验证入口自己的规则：开关、鉴权、来源白名单、并发、报文校验、路由与错误体。
 */
class A2aEntryTest {
    private static final String CODE = "k3Fq9Xw2Lm7Rt1Zb";
    private static final String BASE = "/a2a/" + CODE;
    private static final String TOKEN = "wh_a2a_" + "q".repeat(43);
    private static final String A2A_JSON = "application/a2a+json";
    private static final String TEXT_TASK = "{\"message\":{\"messageId\":\"42584417-02c5-458c-87e6-7ef86149b4ba\",\"role\":\"ROLE_USER\","
            + "\"parts\":[{\"text\":\"请汇总上周的告警处理情况\"}]},\"configuration\":{\"returnImmediately\":true}}";
    /** 同一条消息，不带 configuration：缺省是阻塞模式。 */
    private static final String BLOCKING_TASK = "{\"message\":{\"messageId\":\"42584417-02c5-458c-87e6-7ef86149b4ba\",\"role\":\"ROLE_USER\","
            + "\"parts\":[{\"text\":\"请汇总上周的告警处理情况\"}]}}";
    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 24, 8, 0);

    @TempDir Path temp;

    private final ObjectMapper json = new ObjectMapper();
    private A2aServices services;
    private A2aTasks tasks;
    private A2aTraffic traffic;
    private A2aTraffic.Ticket ticket;
    private Path auditLog;
    private Service service;
    private Task task;
    private A2aProperties properties;

    @BeforeEach
    void entry() throws Exception {
        services = mock(A2aServices.class);
        tasks = mock(A2aTasks.class);
        traffic = mock(A2aTraffic.class);
        ticket = mock(A2aTraffic.Ticket.class);
        when(traffic.enter("cred-1")).thenReturn(ticket);
        auditLog = temp.resolve("a2a-audit.jsonl");
        service = new Service("svc-1", "agent-1", CODE, true, "bob", "BL000012", "TEST", true, true, "[]", 1, 3,
                "admin", "admin", AT, AT);
        task = task("a8700fbf-9db1-49ac-9a7a-09effa113c90", "SUBMITTED", "TEXT", null, null);
        when(services.enabledService(CODE)).thenReturn(service);
        when(services.card(eq(service), anyString())).thenReturn(Map.of("name", "巡检助手", "supportedInterfaces",
                List.of(Map.of("url", "http://10.0.0.8:8080" + BASE, "protocolBinding", "HTTP+JSON", "protocolVersion", "1.0"))));
        when(services.authenticate(anyString())).thenAnswer(invocation -> {
            if (TOKEN.equals(invocation.getArgument(0))) return new Caller("cred-1", "财务对端", Set.of("svc-1"), 100);
            throw A2aProtocol.unauthenticated();
        });
        when(tasks.accept(any(), any(), any())).thenAnswer(invocation -> task);
        when(tasks.current(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(tasks.read(anyString())).thenReturn(task);
        when(tasks.visible(any(), any(), anyString(), eq(false))).thenReturn(task);
        when(tasks.cancel(any(), any(), anyString())).thenReturn(task("a1", "WORKING", "TEXT", null, null));
        properties = properties(true, "", 20, 20);
        mvc = build(properties);
    }

    private MockMvc mvc;

    private A2aProperties properties(boolean publicEntry, String networks, int concurrency, int waits) {
        return new A2aProperties("http://10.0.0.8:8080", networks, concurrency, waits, 1800, "", publicEntry, false);
    }

    private MockMvc build(A2aProperties properties) {
        var filter = new A2aCredentialAuthenticationFilter(services, traffic, properties,
                new CollaborationSwitches(true, false, false, true, false), new A2aAuditLogger(auditLog), json);
        // 独立装配不会自动注册 @AuthenticationPrincipal 的解析器，这里按 WebMvc 的SecurityConfiguration 补上。
        return MockMvcBuilders.standaloneSetup(new A2aProtocolController(services, tasks, properties, json))
                .setCustomArgumentResolvers(new org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver())
                .addFilters(filter)
                .setControllerAdvice(new A2aProtocolController.Errors(json))
                .build();
    }

    private static Task task(String id, String status, String mode, String result, String reason) {
        return new Task(id, "svc-1", "cred-1", mode, null, "42584417-02c5-458c-87e6-7ef86149b4ba", "hash", "请汇总上周的告警处理情况",
                status, "conv-1", "run-1", null, result, reason, null, false, false, 0, AT, AT, AT, AT);
    }

    private static MockHttpServletRequestBuilder from(MockHttpServletRequestBuilder builder, String address) {
        return builder.with(request -> { request.setRemoteAddr(address); return request; });
    }

    // ---- 开关、鉴权与来源 ----

    @Test
    void aClosedEntryAnswers404ToEverythingWithoutTouchingAnyService() throws Exception {
        mvc = build(properties(false, "", 20, 20));
        for (var request : List.of(get(BASE + "/.well-known/agent-card.json"),
                post(BASE + "/message:send").contentType(A2A_JSON).header("Authorization", "Bearer " + TOKEN).content(TEXT_TASK),
                get(BASE + "/tasks/a8700fbf-9db1-49ac-9a7a-09effa113c90").header("Authorization", "Bearer " + TOKEN))) {
            mvc.perform(from(request, "10.0.0.8").header("A2A-Version", "1.0"))
                    .andExpect(status().isNotFound())
                    .andExpect(content().contentTypeCompatibleWith(A2A_JSON))
                    .andExpect(jsonPath("$.error.code").value(404))
                    .andExpect(jsonPath("$.error.status").value("NOT_FOUND"))
                    .andExpect(jsonPath("$.error.message").value("SERVICE_NOT_FOUND"))
                    .andExpect(jsonPath("$.error.details[0].reason").value("SERVICE_NOT_FOUND"))
                    .andExpect(jsonPath("$.error.details[0]['@type']").value("type.googleapis.com/google.rpc.ErrorInfo"));
        }
        verifyNoInteractions(services, tasks, traffic);
    }

    @Test
    void theCardIsPublicWhileEverythingElseNeedsAValidCredential() throws Exception {
        mvc.perform(from(get(BASE + "/.well-known/agent-card.json"), "10.0.0.8").header("A2A-Version", "1.0"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(A2A_JSON))
                .andExpect(jsonPath("$.name").value("巡检助手"))
                .andExpect(jsonPath("$.supportedInterfaces[0].url").value("http://10.0.0.8:8080" + BASE));
        verifyNoInteractions(traffic);

        var missing = mvc.perform(post(BASE + "/message:send").header("A2A-Version", "1.0").contentType(A2A_JSON).content(TEXT_TASK))
                .andExpect(status().isUnauthorized()).andReturn().getResponse();
        assertEquals(A2A_JSON, missing.getContentType());
        for (String token : List.of("wh_a2a_" + "0".repeat(43), "not-a-token")) {
            mvc.perform(from(post(BASE + "/message:send").header("A2A-Version", "1.0").contentType(A2A_JSON).content(TEXT_TASK)
                    .header("Authorization", "Bearer " + token), "10.0.0.8"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(content().contentTypeCompatibleWith(A2A_JSON))
                    .andExpect(jsonPath("$.error.code").value(401))
                    .andExpect(jsonPath("$.error.message").value("REQUEST_REJECTED"))
                    .andExpect(jsonPath("$.error.status").value("UNAUTHENTICATED"));
        }
        // 过期与已吊销由凭据校验给出同一个 401，入口不区分原因。
        when(services.authenticate(TOKEN)).thenAnswer(invocation -> { throw A2aProtocol.unauthenticated(); });
        mvc.perform(send()).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.message").value("REQUEST_REJECTED"));
        verify(tasks, never()).accept(any(), any(), any());
    }

    @Test
    void sourcesOutsideTheAllowlistAreDeniedAndTheEntryIsNotSaturatedByWaitingRequests() throws Exception {
        mvc = build(properties(true, "10.0.0.0/24", 1, 1));
        mvc.perform(from(send(), "10.9.9.9")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(403))
                .andExpect(jsonPath("$.error.message").value("REQUEST_REJECTED"))
                .andExpect(jsonPath("$.error.status").value("PERMISSION_DENIED"));
        verifyNoInteractions(traffic);
        // 白名单内的非回环地址可以到达入口。
        mvc.perform(from(send(), "10.0.0.8")).andExpect(status().isOk());

        // 入口合计只许 1 个并发：第一个请求占着入口时，第二个立即得到 429，不排队。
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(tasks.accept(any(), any(), any())).thenAnswer(invocation -> { entered.countDown(); release.await(5, TimeUnit.SECONDS); return task; });
        var first = new CompletableFuture<Integer>();
        Thread.startVirtualThread(() -> {
            try { first.complete(mvc.perform(send()).andReturn().getResponse().getStatus()); }
            catch (Exception ex) { first.completeExceptionally(ex); }
        });
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var second = mvc.perform(send()).andReturn().getResponse();
        release.countDown();
        assertEquals(429, second.getStatus());
        assertTrue(second.getContentType().startsWith(A2A_JSON));
        assertEquals(200, first.get(10, TimeUnit.SECONDS));
    }

    @Test
    void thePortalJwtFilterDoesNotTryToParseA2ACredentials() throws Exception {
        var tokens = mock(JwtTokenService.class);
        var permissions = mock(PermissionContextService.class);
        var jwt = new JwtAuthenticationFilter(tokens, permissions);
        var request = new MockHttpServletRequest("POST", BASE + "/message:send");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        jwt.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        verifyNoInteractions(tokens);
    }

    // ---- 报文与路由 ----

    @Test
    void protocolMistakesGetTheirOwnReasonCodes() throws Exception {
        mvc.perform(get(BASE + "/.well-known/agent-card.json")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value("VERSION_NOT_SUPPORTED"));
        mvc.perform(get(BASE + "/.well-known/agent-card.json").header("A2A-Version", "1.0.0"))
                .andExpect(jsonPath("$.error.message").value("VERSION_NOT_SUPPORTED"));
        mvc.perform(send().contentType(MediaType.APPLICATION_JSON)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value("CONTENT_TYPE_NOT_SUPPORTED"));
        mvc.perform(send().content("not json")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.error.code").value(400))
                .andExpect(jsonPath("$.error.status").value("INVALID_ARGUMENT"));
        // 任务服务给出的协议拒绝原样返回，并带上出错字段。
        when(tasks.accept(any(), any(), any())).thenThrow(A2aProtocol.inputInvalid(List.of("$.days 应为 integer，实际是 string")));
        mvc.perform(send()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value("INPUT_INVALID"))
                .andExpect(jsonPath("$.error.details[1]['@type']").value("type.googleapis.com/google.rpc.BadRequest"))
                .andExpect(jsonPath("$.error.details[1].fieldViolations[0].field").value("$.days"));
        verify(services, never()).card(any(), anyString());
    }

    @Test
    void oversizedBodiesUnknownPathsAndParametersAreRejectedBeforeTheTaskService() throws Exception {
        mvc.perform(send().content("x".repeat(1024 * 1024 + 1))).andExpect(status().isPayloadTooLarge())
                .andExpect(content().contentTypeCompatibleWith(A2A_JSON))
                .andExpect(jsonPath("$.error.message").value("REQUEST_REJECTED"))
                .andExpect(jsonPath("$.error.status").value("RESOURCE_EXHAUSTED"));
        mvc.perform(send().content("")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.message").value("REQUEST_REJECTED"));
        for (var request : List.of(get(BASE + "/unknown"), post(BASE + "/tasks/a1/sub"), get(BASE + "/tasks?foo=1"),
                get(BASE + "/.well-known/agent-card.json?x=1"), post(BASE + "/message:send?x=1").contentType(A2A_JSON).content(TEXT_TASK))) {
            mvc.perform(request.header("A2A-Version", "1.0").header("Authorization", "Bearer " + TOKEN))
                    .andExpect(status().isNotImplemented())
                    .andExpect(jsonPath("$.error.message").value("UNSUPPORTED_OPERATION"))
                    .andExpect(jsonPath("$.error.status").value("UNIMPLEMENTED"));
        }
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(BASE + "/message:send")
                        .header("A2A-Version", "1.0").header("Authorization", "Bearer " + TOKEN).contentType(A2A_JSON).content(TEXT_TASK))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.message").value("REQUEST_REJECTED"));
        mvc.perform(get(BASE + "/tasks?pageSize=101").header("A2A-Version", "1.0").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.message").value("REQUEST_REJECTED"));
        mvc.perform(get(BASE + "/tasks?pageSize=abc").header("A2A-Version", "1.0").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isBadRequest());
        // 凭据无权访问该服务：403。
        when(services.authenticate(TOKEN)).thenReturn(new Caller("cred-9", "别处的凭据", Set.of("svc-other"), 100));
        when(traffic.enter("cred-9")).thenReturn(mock(A2aTraffic.Ticket.class));
        mvc.perform(send()).andExpect(status().isForbidden()).andExpect(jsonPath("$.error.message").value("REQUEST_REJECTED"));
        verify(tasks, never()).accept(any(), any(), any());
    }

    @Test
    void sendingReturnsTheTaskAndWaitsOnlyWhenNotImmediate() throws Exception {
        mvc.perform(send()).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(A2A_JSON))
                .andExpect(jsonPath("$.task.id").value("a8700fbf-9db1-49ac-9a7a-09effa113c90"))
                .andExpect(jsonPath("$.task.contextId").value("conv-1"))
                .andExpect(jsonPath("$.task.status.state").value("TASK_STATE_SUBMITTED"))
                .andExpect(jsonPath("$.task.artifacts").doesNotExist())
                .andExpect(jsonPath("$.task.history").doesNotExist());
        verify(tasks, never()).read(anyString());

        // 缺省为阻塞模式：最多等服务的阻塞时限（这里 1 秒），期间每秒读一次状态，到点仍返回当前状态。
        long started = System.nanoTime();
        mvc.perform(send().content(TEXT_TASK.replace(",\"configuration\":{\"returnImmediately\":true}", "")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task.status.state").value("TASK_STATE_SUBMITTED"));
        assertTrue(System.nanoTime() - started >= 1_000_000_000L, "等满阻塞时限才返回");
        verify(tasks, atLeast(1)).read(anyString());
    }

    /** 同时等待的请求数达到上限时，后来的请求立即返回当前状态，不再等，也不占住入口。 */
    @Test
    void aLaterBlockingRequestReturnsAtOnceWhenTheWaitersAreFull() throws Exception {
        mvc = build(properties(true, "", 20, 1));
        var waiting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(tasks.read(anyString())).thenAnswer(invocation -> {
            waiting.countDown();
            release.await(5, TimeUnit.SECONDS);
            return task;
        });
        var first = new CompletableFuture<Integer>();
        Thread.startVirtualThread(() -> {
            try { first.complete(mvc.perform(send().content(BLOCKING_TASK)).andReturn().getResponse().getStatus()); }
            catch (Exception ex) { first.completeExceptionally(ex); }
        });
        assertTrue(waiting.await(5, TimeUnit.SECONDS), "第一个请求应已进入等待");

        long started = System.nanoTime();
        var second = mvc.perform(send().content(BLOCKING_TASK)).andReturn().getResponse();
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
        release.countDown();

        assertEquals(200, second.getStatus());
        assertEquals("TASK_STATE_SUBMITTED", json.readTree(second.getContentAsString()).path("task").path("status").path("state").asText());
        assertTrue(elapsedMillis < 800, "等待数已满时应立即返回，实际 " + elapsedMillis + " 毫秒");
        verify(tasks, times(1)).read(anyString());
        assertEquals(200, first.get(10, TimeUnit.SECONDS));
    }

    @Test
    void getCancelAndListFollowTheContract() throws Exception {
        when(tasks.visible(any(), any(), eq("done-text"), eq(false))).thenReturn(task("done-text", "COMPLETED", "TEXT", "上周共处理告警 12 条", null));
        mvc.perform(authed(BASE + "/tasks/done-text")).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("done-text"))
                .andExpect(jsonPath("$.status.state").value("TASK_STATE_COMPLETED"))
                .andExpect(jsonPath("$.artifacts[0].artifactId").value("done-text"))
                .andExpect(jsonPath("$.artifacts[0].parts[0].text").value("上周共处理告警 12 条"));
        when(tasks.visible(any(), any(), eq("done-data"), eq(false))).thenReturn(task("done-data", "COMPLETED", "DATA", "{\"total\":3}", null));
        mvc.perform(authed(BASE + "/tasks/done-data"))
                .andExpect(jsonPath("$.artifacts[0].parts[0].data.total").value(3));
        when(tasks.visible(any(), any(), eq("bad"), eq(false))).thenReturn(task("bad", "FAILED", "TEXT", null, "RUN_FAILED"));
        mvc.perform(authed(BASE + "/tasks/bad"))
                .andExpect(jsonPath("$.status.state").value("TASK_STATE_FAILED"))
                .andExpect(jsonPath("$.metadata.reason").value("RUN_FAILED"))
                .andExpect(jsonPath("$.artifacts").doesNotExist());
        // 任务不属于当前凭据：任务服务抛 404。
        when(tasks.visible(any(), any(), eq("theirs"), eq(false))).thenThrow(A2aProtocol.taskNotFound());
        mvc.perform(authed(BASE + "/tasks/theirs")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.message").value("TASK_NOT_FOUND"));

        mvc.perform(post(BASE + "/tasks/a1:cancel").header("A2A-Version", "1.0").header("Authorization", "Bearer " + TOKEN)
                        .contentType(A2A_JSON).content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status.state").value("TASK_STATE_WORKING"));
        // POST 的 Content-Type 是必填：不带内容类型被拒；带了内容类型而没有请求体的客户端可以不带 {}。
        mvc.perform(post(BASE + "/tasks/a1:cancel").header("A2A-Version", "1.0").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.message").value("CONTENT_TYPE_NOT_SUPPORTED"));
        mvc.perform(post(BASE + "/tasks/a1:cancel").header("A2A-Version", "1.0").header("Authorization", "Bearer " + TOKEN).contentType(A2A_JSON))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value("a1")).andExpect(jsonPath("$.status.state").value("TASK_STATE_WORKING"));
        mvc.perform(post(BASE + "/tasks/a1:cancel").header("A2A-Version", "1.0").header("Authorization", "Bearer " + TOKEN)
                        .contentType(A2A_JSON).content("{\"force\":true}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.message").value("REQUEST_REJECTED"));
        when(tasks.cancel(any(), any(), eq("ended"))).thenThrow(A2aProtocol.notCancelable());
        mvc.perform(post(BASE + "/tasks/ended:cancel").header("A2A-Version", "1.0").header("Authorization", "Bearer " + TOKEN)
                        .contentType(A2A_JSON).content("{}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.message").value("TASK_NOT_CANCELABLE"));

        when(tasks.page(any(), any(), eq(1), eq("1"))).thenReturn(new A2aTasks.TaskPage(List.of(task), 3, "2"));
        mvc.perform(authed(BASE + "/tasks?pageSize=1&pageToken=1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.tasks[0].id").value("a8700fbf-9db1-49ac-9a7a-09effa113c90"))
                .andExpect(jsonPath("$.totalSize").value(3))
                .andExpect(jsonPath("$.pageSize").value(1))
                .andExpect(jsonPath("$.nextPageToken").value("2"));
        when(tasks.page(any(), any(), eq(20), eq(""))).thenReturn(new A2aTasks.TaskPage(List.of(), 0, ""));
        mvc.perform(authed(BASE + "/tasks")).andExpect(jsonPath("$.nextPageToken").value(""));
    }

    @Test
    void platformFailuresBecome503AndTheAuditLogNeverCarriesBodiesOrTokens() throws Exception {
        when(tasks.accept(any(), any(), any())).thenThrow(new IllegalStateException("database is down"));
        var failed = mvc.perform(send()).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.message").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.error.status").value("UNAVAILABLE")).andReturn().getResponse().getContentAsString();
        assertFalse(failed.contains("database is down"));

        reset(tasks);
        when(tasks.accept(any(), any(), any())).thenAnswer(invocation -> task);
        when(tasks.current(any())).thenAnswer(invocation -> invocation.getArgument(0));
        mvc.perform(send()).andExpect(status().isOk());
        mvc.perform(sendWith("wh_a2a_" + "0".repeat(43))).andExpect(status().isUnauthorized());
        String audit = Files.readString(auditLog);
        assertTrue(audit.contains("\"operation\":\"message:send\"") && audit.contains("\"credential\":\"财务对端\"")
                && audit.contains("\"service\":\"" + CODE + "\"") && audit.contains("\"status\":200"), audit);
        assertTrue(audit.contains("\"status\":401") && audit.contains("\"reason\":\"REQUEST_REJECTED\""), audit);
        assertFalse(audit.contains(TOKEN), "审计里不含凭据明文");
        assertFalse(audit.contains("请汇总上周的告警处理情况"), "审计里不含报文正文");
        verify(ticket, times(2)).close();
    }

    @Test
    void internalHelpersNameTheOperationAndTheService() {
        assertEquals("agent-card", A2aCredentialAuthenticationFilter.operation("GET", BASE + "/.well-known/agent-card.json"));
        assertEquals("message:send", A2aCredentialAuthenticationFilter.operation("POST", BASE + "/message:send"));
        assertEquals("tasks.list", A2aCredentialAuthenticationFilter.operation("GET", BASE + "/tasks"));
        assertEquals("tasks.get", A2aCredentialAuthenticationFilter.operation("GET", BASE + "/tasks/a1"));
        assertEquals("tasks.cancel", A2aCredentialAuthenticationFilter.operation("POST", BASE + "/tasks/a1:cancel"));
        assertEquals("other", A2aCredentialAuthenticationFilter.operation("POST", BASE + "/unknown"));
        assertEquals(CODE, A2aCredentialAuthenticationFilter.serviceCode(BASE + "/tasks"));
        var line = new java.util.LinkedHashMap<String, Object>();
        line.put("a", "x\"y");
        line.put("b", null);
        line.put("n", 1);
        assertEquals("{\"a\":\"x\\\"y\",\"b\":null,\"n\":1}", A2aAuditLogger.json(line));
    }

    private static MockHttpServletRequestBuilder authed(String path) {
        return get(path).header("A2A-Version", "1.0").header("Authorization", "Bearer " + TOKEN);
    }

    private MockHttpServletRequestBuilder send() { return sendWith(TOKEN); }

    private static MockHttpServletRequestBuilder sendWith(String token) {
        return post(BASE + "/message:send").header("A2A-Version", "1.0").header("Authorization", "Bearer " + token)
                .contentType(A2A_JSON).content(TEXT_TASK);
    }
}
