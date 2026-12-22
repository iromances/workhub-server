package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentProviderBinding;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;

/**
 * turn 只用于定位。CLI 得到的是绑定到员工、轮次和本次领取令牌的凭据，生命周期随租约续期，
 * 取消、过期、重新领取或结束立即失效。不同实例使用同一服务端密钥验签。
 */
@Service
public class AgentMcpAuthentication {
    public static final String PREFIX = "wh_agent_v1_";
    private final AgentMapper agents;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public AgentMcpAuthentication(AgentMapper agents, ObjectMapper json) {
        this(agents, json, Clock.systemUTC());
    }

    AgentMcpAuthentication(AgentMapper agents, ObjectMapper json, Clock clock) {
        this.agents = agents;
        this.json = json;
        this.clock = clock;
    }

    static String issue(String secret, AgentRunEntity run) {
        if (secret == null || secret.isBlank()) return null;
        if (run.toolToken() == null || run.toolToken().isBlank()) throw new IllegalStateException("对话轮次缺少工具令牌");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String binding = String.join("\n", PREFIX, run.id(), run.agentId(), run.toolToken());
            return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(
                    mac.doFinal(binding.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("无法签发本轮 MCP 凭据", ex);
        }
    }

    public McpCallerContext authenticate(String secret, String bearer, String turn) {
        if (secret == null || secret.isBlank() || bearer == null || !bearer.startsWith(PREFIX)
                || bearer.length() != PREFIX.length() + 43) return null;
        try {
            var run = active(turn);
            if (run == null || !MessageDigest.isEqual(issue(secret, run).getBytes(StandardCharsets.UTF_8),
                    bearer.getBytes(StandardCharsets.UTF_8))) return null;
            return McpCallerContext.employee(run.id(), run.agentId());
        } catch (RuntimeException ex) {
            // 认证存储故障时留在未认证状态，不把包含轮次绑定值的底层异常带给请求方。
            return null;
        }
    }

    /** 查询前和交付前均复核，避免长查询越过取消或重新领取的边界。 */
    public AgentRunEntity requireActive(McpCallerContext caller, String turn) {
        var run = active(turn);
        if (run == null || !caller.isEmployee() || !run.id().equals(caller.clientId())
                || !run.agentId().equals(caller.clientName())) {
            throw new org.springframework.security.access.AccessDeniedException("员工轮次失效");
        }
        return run;
    }

    private AgentRunEntity active(String turn) {
        if (turn == null || turn.isBlank() || turn.length() > 128) return null;
        var run = agents.findActiveRunByToolToken(turn);
        if (run == null || !turn.equals(run.toolToken()) || !"RUNNING".equals(run.status())
                || run.cancelRequested() || run.leaseUntil() == null
                || !run.leaseUntil().isAfter(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))) return null;
        try {
            var binding = json.readValue(run.providerBindingJson(), AgentProviderBinding.class);
            return binding != null && "CLI".equals(binding.channelType()) ? run : null;
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException ex) {
            return null;
        }
    }
}
