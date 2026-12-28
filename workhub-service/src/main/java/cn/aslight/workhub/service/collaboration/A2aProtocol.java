package cn.aslight.workhub.service.collaboration;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;

/** REQ-79894896：A2A 对外入口的协议常量与协议格式的错误。错误体是 google.rpc.Status 形式，message 与 details[].reason 是同一个原因代码。 */
public final class A2aProtocol {
    private A2aProtocol() {}

    public static final String CONTENT_TYPE = "application/a2a+json";
    public static final String VERSION = "1.0";
    public static final String ERROR_INFO_TYPE = "type.googleapis.com/google.rpc.ErrorInfo";
    public static final String BAD_REQUEST_TYPE = "type.googleapis.com/google.rpc.BadRequest";
    public static final String ROOT = "/a2a";
    public static final int BODY_MAX = 1024 * 1024;
    public static final int BLOCKING_MAX_SECONDS = 60;
    public static final int DEFAULT_BLOCKING_SECONDS = 25;

    /** A2A 的五种任务状态在协议里的写法。 */
    public static String taskState(String status) {
        return switch (status) {
            case "SUBMITTED" -> "TASK_STATE_SUBMITTED";
            case "WORKING" -> "TASK_STATE_WORKING";
            case "COMPLETED" -> "TASK_STATE_COMPLETED";
            case "FAILED" -> "TASK_STATE_FAILED";
            case "CANCELED" -> "TASK_STATE_CANCELED";
            default -> throw new IllegalArgumentException("未知的任务状态: " + status);
        };
    }

    public static final class Rejected extends RuntimeException {
        public final int http;
        public final String status;
        public final String reason;
        public final List<Map<String, Object>> details;

        Rejected(int http, String status, String reason, List<Map<String, Object>> details) {
            super(reason);
            this.http = http;
            this.status = status;
            this.reason = reason;
            this.details = details == null ? List.of() : List.copyOf(details);
        }
    }

    public static Rejected reject(int http, String reason) {
        String status = switch (http) {
            case 400 -> "INVALID_ARGUMENT";
            case 401 -> "UNAUTHENTICATED";
            case 403 -> "PERMISSION_DENIED";
            case 404 -> "NOT_FOUND";
            case 409 -> "FAILED_PRECONDITION";
            case 413, 429 -> "RESOURCE_EXHAUSTED";
            case 501 -> "UNIMPLEMENTED";
            case 503 -> "UNAVAILABLE";
            default -> "INTERNAL";
        };
        return new Rejected(http, status, reason, null);
    }

    public static Rejected versionUnsupported() { return reject(400, "VERSION_NOT_SUPPORTED"); }
    public static Rejected contentType() { return reject(400, "CONTENT_TYPE_NOT_SUPPORTED"); }
    public static Rejected requestRejected() { return reject(400, "REQUEST_REJECTED"); }
    public static Rejected invalidRequest() { return reject(400, "INVALID_REQUEST"); }
    public static Rejected modeNotAllowed() { return reject(400, "MODE_NOT_ALLOWED"); }
    public static Rejected skillNotFound() { return reject(400, "SKILL_NOT_FOUND"); }
    public static Rejected unauthenticated() { return reject(401, "REQUEST_REJECTED"); }
    public static Rejected forbidden() { return reject(403, "REQUEST_REJECTED"); }
    public static Rejected serviceNotFound() { return reject(404, "SERVICE_NOT_FOUND"); }
    public static Rejected taskNotFound() { return reject(404, "TASK_NOT_FOUND"); }
    public static Rejected conflict() { return reject(409, "MESSAGE_CONFLICT"); }
    public static Rejected notCancelable() { return reject(409, "TASK_NOT_CANCELABLE"); }
    public static Rejected tooLarge() { return reject(413, "REQUEST_REJECTED"); }
    public static Rejected rateLimited() { return reject(429, "RATE_LIMITED"); }
    public static Rejected quotaExhausted() { return reject(429, "QUOTA_EXHAUSTED"); }
    public static Rejected unsupported() { return reject(501, "UNSUPPORTED_OPERATION"); }
    public static Rejected unavailable() { return reject(503, "UNAVAILABLE"); }

    /** 输入不符合技能的输入约定时另附 BadRequest，逐个列出出错字段。 */
    public static Rejected inputInvalid(List<String> errors) {
        var violations = errors.stream().map(error -> {
            int split = error.indexOf(' ');
            String field = split < 0 ? "" : error.substring(0, split);
            String description = split < 0 ? error : error.substring(split + 1);
            return Map.<String, Object>of("field", field, "description", description);
        }).toList();
        return new Rejected(400, "INVALID_ARGUMENT", "INPUT_INVALID",
                List.of(Map.of("@type", BAD_REQUEST_TYPE, "fieldViolations", violations)));
    }

    /** 协议响应统一按 UTF-8 写出，Content-Type 精确为 application/a2a+json，不带字符集参数。 */
    public static byte[] utf8(ObjectMapper json, Object body) { return json.writeValueAsString(body).getBytes(java.nio.charset.StandardCharsets.UTF_8); }

    public static Map<String, Object> body(Rejected ex) {
        var info = new java.util.LinkedHashMap<String, Object>();
        info.put("@type", ERROR_INFO_TYPE);
        info.put("domain", "a2a-protocol.org");
        info.put("reason", ex.reason);
        var details = new java.util.ArrayList<Map<String, Object>>();
        details.add(info);
        details.addAll(ex.details);
        var error = new java.util.LinkedHashMap<String, Object>();
        error.put("code", ex.http);
        error.put("status", ex.status);
        error.put("message", ex.reason);
        error.put("details", details);
        return Map.of("error", error);
    }
}
