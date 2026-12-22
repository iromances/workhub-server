package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

/** 管理接口拒绝原因单独提交，入参只有当前登录身份、对象标识和固定错误码。 */
@Service
public class AgentMemoryRejections {
    private final AgentMapper mapper;
    private final ObjectMapper json;

    public AgentMemoryRejections(AgentMapper mapper, ObjectMapper json) {
        this.mapper = mapper;
        this.json = json;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(String agentId, String actor, String code) {
        if (agentId == null || !agentId.matches("[0-9A-Za-z_-]{1,36}") || actor == null) return;
        mapper.insertAudit(AgentMemoryFiles.id(), "MEMORY", agentId, "MEMORY_REJECTED", actor,
                json.writeValueAsString(Map.of("reasonCode", code)), LocalDateTime.now(ZoneOffset.UTC));
    }
}
