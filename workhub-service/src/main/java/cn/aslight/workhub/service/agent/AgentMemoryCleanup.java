package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

/** 先跟随删除事务登记，再于提交后清理。即使进程中断，未完成的登记仍可查。 */
@Service
public class AgentMemoryCleanup {
    private final AgentMapper mapper;
    private final AgentWorkspaceService files;
    private final ObjectMapper json;
    private final TransactionTemplate audit;

    public AgentMemoryCleanup(AgentMapper mapper, AgentWorkspaceService files, ObjectMapper json, PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.files = files;
        this.json = json;
        audit = new TransactionTemplate(manager);
        audit.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    void schedule(String agent, String conversation, String actor) {
        String ticket = AgentMemoryFiles.id();
        String object = conversation == null ? "AGENT" : "CONVERSATION";
        String id = conversation == null ? agent : conversation;
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw AgentMemoryException.unavailable();
        mapper.insertAudit(AgentMemoryFiles.id(), object, id, "CLEANUP_PENDING", actor,
                json.writeValueAsString(Map.of("ticket", ticket, "agent", agent)), LocalDateTime.now(ZoneOffset.UTC));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try {
                    String result = conversation == null ? files.deleteWorkspace(agent)
                            : files.deleteConversationFiles(agent, conversation);
                    String action = "待补偿".equals(result) ? "CLEANUP_FAILED" : "DELETE_WORKSPACE";
                    audit.executeWithoutResult(status -> mapper.insertAudit(AgentMemoryFiles.id(), object, id, action, actor,
                            json.writeValueAsString(Map.of("ticket", ticket, "result", result)), LocalDateTime.now(ZoneOffset.UTC)));
                } catch (RuntimeException ex) {
                    LoggerFactory.getLogger(AgentMemoryCleanup.class).warn("工位清理待核对，登记号={}", ticket);
                }
            }
        });
    }
}
