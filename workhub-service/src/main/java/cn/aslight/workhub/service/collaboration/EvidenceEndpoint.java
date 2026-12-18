package cn.aslight.workhub.service.collaboration;

import com.sun.net.httpserver.*;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

/** 独立的回环 HTTP 入口。只由隔离测试或显式提供的连接装配，不自动监听端口。 */
public final class EvidenceEndpoint implements HttpHandler {
    public record Identity(String alias,String item,String bearerHash,Instant expiresAt) {}
    private final EvidenceProtocol protocol;
    private volatile List<Identity> identities;
    private final ObjectMapper json;
    private final Clock clock;
    private final java.util.concurrent.Semaphore slots=new java.util.concurrent.Semaphore(5);

    public EvidenceEndpoint(EvidenceProtocol protocol,List<Identity> identities,ObjectMapper json,Clock clock) {
        this.protocol=protocol;
        this.identities=List.copyOf(identities);
        this.json=json;
        this.clock=clock;
    }

    /** 宿主原子替换凭据清单，不接受远端指定的身份或团队。 */
    public void rotate(List<Identity> identities) {
        this.identities=List.copyOf(identities);
    }

    private Identity authenticate(HttpExchange exchange) {
        if (!exchange.getRemoteAddress().getAddress().isLoopbackAddress()) throw denied();
        String header=exchange.getRequestHeaders().getFirst("Authorization");
        if (header==null || !header.startsWith("Bearer ") || header.length()<=7) throw new Rejected(401,"身份无效");
        byte[] candidate=hash(header.substring(7)).getBytes(StandardCharsets.US_ASCII);
        for (var identity:identities)
            if (MessageDigest.isEqual(candidate,identity.bearerHash.getBytes(StandardCharsets.US_ASCII))
                    && identity.expiresAt.isAfter(clock.instant())) return identity;
        throw new Rejected(401,"身份无效");
    }

    private Object card(String base) {
        var api=new HashMap<String,String>(Map.of("url",base,"protocolVersion","1.0","protocolBinding","HTTP+JSON"));
        if(!protocol.tenant.isEmpty()) api.put("tenant",protocol.tenant);
        return fields("name","WorkHub Evidence","version","1.0","description","合成材料完整性核对",
                "supportedInterfaces",List.of(api),
                "securitySchemes",Map.of("auth",Map.of("httpAuthSecurityScheme",Map.of("scheme","bearer"))),
                "securityRequirements",List.of(Map.of("schemes",Map.of("auth",List.of()))),
                "capabilities",Map.of("streaming",false,"pushNotifications",false,"extendedAgentCard",false),
                "defaultInputModes",List.of("application/json"),"defaultOutputModes",List.of("application/json"),
                "skills",List.of(Map.of("id","check-evidence","name","材料核对","description","仅比较合成检查项","tags",List.of("demo"))));
    }

    private Object error(int status,String reason) {
        String code=switch(status) {
            case 401 -> "UNAUTHENTICATED";
            case 403 -> "PERMISSION_DENIED";
            case 404 -> "NOT_FOUND";
            case 409 -> "FAILED_PRECONDITION";
            case 413,429 -> "RESOURCE_EXHAUSTED";
            case 501 -> "UNIMPLEMENTED";
            case 503 -> "UNAVAILABLE";
            default -> "INVALID_ARGUMENT";
        };
        return Map.of("error",Map.of("code",status,"status",code,"message",reason,"details",List.of(
                Map.of("@type","type.googleapis.com/google.rpc.ErrorInfo","domain","a2a-protocol.org","reason",reason))));
    }

    @Override public void handle(HttpExchange exchange) throws IOException {
        int status=200;
        Object reply;
        String path=exchange.getRequestURI().toString();
        boolean acquired=slots.tryAcquire();
        try {
            if(!acquired) throw new Rejected(429,"RATE_LIMITED");
            var identity=authenticate(exchange);
            if (!"1.0".equals(exchange.getRequestHeaders().getFirst("A2A-Version"))) throw invalid("VERSION_NOT_SUPPORTED");
            var headers=exchange.getRequestHeaders().get("A2A-Tenant");
            if(protocol.tenant.isEmpty()?headers!=null:headers==null || headers.size()!=1 ||
                    !protocol.tenant.equals(headers.getFirst()) || !(exchange instanceof HttpsExchange)) throw denied();
            if (path.equals("/.well-known/agent-card.json") && "GET".equals(exchange.getRequestMethod()))
                reply=protocol.inboundRequest(()->card((exchange instanceof HttpsExchange?"https":"http")+"://127.0.0.1:"+exchange.getLocalAddress().getPort()));
            else {
                if ("POST".equals(exchange.getRequestMethod()) && !EvidenceProtocol.MIME.equals(exchange.getRequestHeaders().getFirst("Content-Type")))
                    throw invalid("CONTENT_TYPE_NOT_SUPPORTED");
                reply=protocol.inboundRequest(()->protocol.inbound(identity.alias,identity.item,exchange.getRequestMethod(),path,
                        exchange.getRequestBody().readNBytes(EvidenceProtocol.LIMIT+1)));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            status=503;
            reply=error(status,"SERVICE_UNAVAILABLE");
        } catch (Rejected e) {
            status=e.status;
            reply=error(status,switch(status) {
                case 404 -> "TASK_NOT_FOUND";
                case 409 -> path.endsWith(":cancel")?"TASK_NOT_CANCELABLE":"MESSAGE_CONFLICT";
                case 501 -> "UNSUPPORTED_OPERATION";
                default -> e.getMessage().equals("VERSION_NOT_SUPPORTED")?"VERSION_NOT_SUPPORTED":"REQUEST_REJECTED";
            });
        } catch (org.springframework.dao.DataAccessException ex) {
            status=503;
            reply=error(status,"SERVICE_UNAVAILABLE");
        } catch (RuntimeException ex) {
            status=400;
            reply=error(status,"INVALID_REQUEST");
        } finally {
            if(acquired) slots.release();
        }
        byte[] output=json.writeValueAsBytes(reply);
        if(output.length>EvidenceProtocol.LIMIT) {
            status=413;
            output=json.writeValueAsBytes(error(status,"RESPONSE_TOO_LARGE"));
        }
        exchange.getResponseHeaders().set("Content-Type",EvidenceProtocol.MIME);
        exchange.sendResponseHeaders(status,output.length);
        try(var stream=exchange.getResponseBody()) { stream.write(output); }
    }
}
