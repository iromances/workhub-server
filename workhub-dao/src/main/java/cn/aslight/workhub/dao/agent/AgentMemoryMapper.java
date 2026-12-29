package cn.aslight.workhub.dao.agent;

import cn.aslight.workhub.model.agent.AgentMemoryData.*;
import org.apache.ibatis.annotations.*;

import java.time.LocalDateTime;
import java.util.List;

/** 与 AgentMapper 共用会话和事务。跨节点提交一律以代次和租约为准。 */
public interface AgentMemoryMapper {
    String HEAD = "agent_id, store_id, current_version_id, generation, state, updated_at";
    String VERSION = "version_id, agent_id, parent_id, manifest_sha256, entry_count, origin, actor, run_id, created_at";
    String BINDING = "conversation_id, agent_id, line_code, env_code, last_run_id, boundary_hash, safe_from_ordinal, session_store, version";
    String CONTEXT = "run_id, conversation_id, agent_id, actor_id, source, source_ref, memory_mode, line_code, env_code,"
            + " boundary_hash, consumed_refs, safe_from_ordinal, generation, status, execution_id, lease_hash";
    String GRANT_FIELDS = "grant_id, kind, source_agent_id, entry_id, entry_revision, target_agent_id, owner_id, line_code,"
            + " env_code, status, reviewer_id, expires_at, version, reason, created_at";
    String OPERATION = "operation_id, agent_id, actor_id, operation, request_key, payload_hash, expected_generation,"
            + " state, version_id, plan_ref, result_ref, created_at";

    @Insert("INSERT INTO pm_agent_memory_head(agent_id, generation, state, updated_at) VALUES(#{id},0,'READY',#{now})")
    void initializeMemory(@Param("id") String id, @Param("now") LocalDateTime now);

    @Select("SELECT DISTINCT store_id FROM pm_agent_memory_head WHERE store_id IS NOT NULL LIMIT 2")
    List<String> committedMemoryStores();

    record PublishedManifest(String agentId, String versionId, String manifestSha256) {}

    @Select("""
            SELECT h.agent_id, h.current_version_id AS version_id, v.manifest_sha256
            FROM pm_agent_memory_head h
            LEFT JOIN pm_agent_memory_version v ON v.version_id=h.current_version_id AND v.agent_id=h.agent_id
            WHERE h.current_version_id IS NOT NULL
            """)
    List<PublishedManifest> publishedMemoryManifests();

    @Select("SELECT " + HEAD + " FROM pm_agent_memory_head WHERE agent_id=#{id}")
    Head memoryHead(String id);

    @Select("SELECT " + HEAD + " FROM pm_agent_memory_head WHERE agent_id=#{id} FOR UPDATE")
    Head lockMemoryHead(String id);

    // 只接受升级时留下的空白头。曾预检、迁移、发布或参与共享的员工留给原流程处理。
    String INITIAL_MEMORY = "SELECT " + HEAD + " FROM pm_agent_memory_head h " + """
            WHERE h.state='BLOCKED' AND h.generation=0 AND h.store_id IS NULL AND h.current_version_id IS NULL
              AND EXISTS (SELECT 1 FROM pm_agent_definition a WHERE a.id=h.agent_id)
              AND NOT EXISTS (SELECT 1 FROM pm_agent_memory_operation o WHERE o.agent_id=h.agent_id)
              AND NOT EXISTS (SELECT 1 FROM pm_agent_memory_version v WHERE v.agent_id=h.agent_id)
              AND NOT EXISTS (SELECT 1 FROM pm_agent_memory_grant g WHERE g.source_agent_id=h.agent_id OR g.target_agent_id=h.agent_id)
              AND NOT EXISTS (SELECT 1 FROM pm_agent_memory_context c WHERE c.agent_id=h.agent_id AND c.status='ACTIVE')
              AND NOT EXISTS (SELECT 1 FROM pm_agent_run r WHERE r.agent_id=h.agent_id AND r.status IN ('QUEUED','RUNNING','CANCELLING'))
            """;

    @Select(INITIAL_MEMORY + " ORDER BY h.agent_id")
    List<Head> idleInitialMemoryHeads();

    @Select(INITIAL_MEMORY + " AND h.agent_id=#{id} FOR UPDATE")
    Head lockIdleInitialMemoryHead(String id);

    @Update("""
            UPDATE pm_agent_memory_head SET current_version_id=#{currentVersionId},store_id=#{storeId},
            generation=generation+1,state='READY',updated_at=#{updatedAt}
            WHERE agent_id=#{agentId} AND generation=#{generation} AND state=#{state}
            """)
    int publishMemory(Head head);

    @Update("""
            UPDATE pm_agent_memory_head SET state=#{next}, updated_at=#{now}
            WHERE agent_id=#{head.agentId} AND generation=#{head.generation} AND state=#{head.state}
            """)
    int changeMemoryState(@Param("head") Head head, @Param("next") String next, @Param("now") LocalDateTime now);

    @Insert("INSERT INTO pm_agent_memory_version(" + VERSION + ") VALUES(#{versionId},#{agentId},#{parentId},"
            + "#{manifestSha256},#{entryCount},#{origin},#{actor},#{runId},#{createdAt})")
    void insertMemoryVersion(Version version);

    @Select("SELECT " + VERSION + " FROM pm_agent_memory_version WHERE agent_id=#{agentId} AND version_id=#{versionId}")
    Version memoryVersion(@Param("agentId") String agentId, @Param("versionId") String versionId);

    @Insert("INSERT INTO pm_agent_memory_binding(" + BINDING + ") VALUES(#{conversationId},#{agentId},#{lineCode},"
            + "#{envCode},#{lastRunId},#{boundaryHash},#{safeFromOrdinal},#{sessionStore},#{version})")
    void insertMemoryBinding(Binding binding);

    @Select("SELECT " + BINDING + " FROM pm_agent_memory_binding WHERE conversation_id=#{id}")
    Binding memoryBinding(String id);

    @Update("""
            UPDATE pm_agent_memory_binding SET last_run_id=#{lastRunId}, boundary_hash=#{boundaryHash},
            safe_from_ordinal=#{safeFromOrdinal}, session_store=#{sessionStore}, version=version+1
            WHERE conversation_id=#{conversationId} AND agent_id=#{agentId} AND version=#{version}
            """)
    int updateMemoryBinding(Binding binding);

    @Insert("INSERT INTO pm_agent_memory_context(" + CONTEXT + ") VALUES(#{runId},#{conversationId},#{agentId},"
            + "#{actorId},#{source},#{sourceRef},#{memoryMode},#{lineCode},#{envCode},#{boundaryHash},#{consumedRefs},"
            + "#{safeFromOrdinal},#{generation},#{status},#{executionId},#{leaseHash})")
    void insertMemoryContext(Context context);

    record Replay(String question, String answer, String runId) {}

    /** 只回放同一授权边界中正式完成的问答，排除本轮、后续排队项及失败或被撤销的消息。 */
    @Select("""
            SELECT q.content AS question, a.content AS answer, a.run_id AS run_id
            FROM pm_agent_message a
            JOIN pm_agent_message q ON q.conversation_id=a.conversation_id AND q.agent_id=a.agent_id
                AND q.ordinal=a.ordinal-1 AND q.role='USER'
            JOIN pm_agent_run r ON r.id=a.run_id AND r.message_id=a.id AND r.conversation_id=a.conversation_id
                AND r.agent_id=a.agent_id AND r.status='COMPLETED'
            JOIN pm_agent_memory_context c ON c.run_id=r.id AND c.agent_id=a.agent_id
                AND c.conversation_id=a.conversation_id AND c.status='COMMITTED'
            JOIN pm_agent_message m ON m.conversation_id=a.conversation_id AND m.run_id=#{runId} AND m.role='ASSISTANT'
            WHERE a.conversation_id=#{conversationId} AND a.agent_id=#{agentId} AND a.role='ASSISTANT'
              AND c.boundary_hash=#{boundaryHash} AND c.actor_id=#{actorId}
              AND q.ordinal>=#{safeFromOrdinal} AND a.ordinal<m.ordinal-1
            ORDER BY a.ordinal DESC
            """)
    List<Replay> memoryHistory(Context context);

    @Select("SELECT " + CONTEXT + " FROM pm_agent_memory_context WHERE run_id=#{id}")
    Context memoryContext(String id);

    /** 认领时写入本轮实际生效的模式：与入队时相同，或存储核验不过而降级为 NONE。 */
    @Update("""
            UPDATE pm_agent_memory_context SET memory_mode=#{memoryMode}, boundary_hash=#{boundaryHash},
            consumed_refs=#{consumedRefs}, safe_from_ordinal=#{safeFromOrdinal}, generation=#{generation}, status='ACTIVE',
            execution_id=#{executionId}, lease_hash=#{leaseHash}
            WHERE run_id=#{runId} AND agent_id=#{agentId} AND status IN ('QUEUED','ACTIVE')
            """)
    int activateMemoryContext(Context context);

    @Update("""
            UPDATE pm_agent_memory_context SET consumed_refs=#{consumedRefs}
            WHERE run_id=#{runId} AND execution_id=#{executionId} AND status='ACTIVE' AND lease_hash=#{leaseHash}
            """)
    int recordConsumedMemory(Context context);

    @Update("""
            UPDATE pm_agent_memory_context SET status=#{status}
            WHERE run_id=#{runId} AND execution_id=#{executionId} AND status='ACTIVE'
            """)
    int finishMemoryContext(@Param("runId") String runId, @Param("executionId") String executionId,
                            @Param("status") String status);

    @Select("SELECT " + CONTEXT + " FROM pm_agent_memory_context WHERE agent_id=#{agentId} AND status='ACTIVE'")
    List<Context> activeMemoryContexts(String agentId);

    @Insert("INSERT INTO pm_agent_memory_grant(" + GRANT_FIELDS + ") VALUES(#{grantId},#{kind},#{sourceAgentId},"
            + "#{entryId},#{entryRevision},#{targetAgentId},#{ownerId},#{lineCode},#{envCode},#{status},#{reviewerId},"
            + "#{expiresAt},#{version},#{reason},#{createdAt})")
    void insertMemoryGrant(Grant grant);

    @Select("SELECT " + GRANT_FIELDS + " FROM pm_agent_memory_grant WHERE grant_id=#{id}")
    Grant memoryGrant(String id);

    @Select("SELECT " + GRANT_FIELDS + " FROM pm_agent_memory_grant WHERE grant_id=#{id} FOR UPDATE")
    Grant lockMemoryGrant(String id);

    @Select("SELECT " + GRANT_FIELDS + " FROM pm_agent_memory_grant WHERE source_agent_id=#{id} ORDER BY created_at DESC,grant_id")
    List<Grant> outgoingMemoryGrants(String id);

    @Select("SELECT " + GRANT_FIELDS + " FROM pm_agent_memory_grant WHERE target_agent_id=#{id} AND status='ACTIVE' ORDER BY grant_id")
    List<Grant> incomingMemoryGrants(String id);

    @Select("SELECT " + GRANT_FIELDS + " FROM pm_agent_memory_grant WHERE "
            + "(target_agent_id=#{id} OR source_agent_id=#{id}) AND status IN ('ACTIVE','PENDING') ORDER BY grant_id FOR UPDATE")
    List<Grant> lockRelevantMemoryGrants(String id);

    @Update("""
            UPDATE pm_agent_memory_grant SET status=#{state}, reviewer_id=#{reviewer}, version=version+1,
                reason=#{reason} WHERE grant_id=#{grant.grantId} AND version=#{grant.version} AND status=#{grant.status}
            """)
    int changeMemoryGrant(@Param("grant") Grant grant, @Param("state") String state,
                          @Param("reviewer") Long reviewer, @Param("reason") String reason);

    @Insert("INSERT INTO pm_agent_memory_operation(" + OPERATION + ") VALUES(#{operationId},#{agentId},#{actorId},"
            + "#{operation},#{requestKey},#{payloadHash},#{expectedGeneration},#{state},#{versionId},#{planRef},#{resultRef},#{createdAt})")
    void insertMemoryOperation(Operation operation);

    /** 存储核验使用保留的系统身份。确认的是临时文件和活锁，不以目录字符串判定同盘。 */
    @Select("SELECT " + OPERATION + " FROM pm_agent_memory_operation WHERE agent_id='@STORE' AND operation='PROBE' AND actor_id=0")
    Operation storageProbe();

    @Insert("""
            INSERT IGNORE INTO pm_agent_memory_operation(operation_id,agent_id,actor_id,operation,request_key,
            payload_hash,expected_generation,state,version_id,created_at)
            VALUES(#{probe},'@STORE',0,'PROBE','root',#{digest},0,'ACTIVE',#{store},CURRENT_TIMESTAMP)
            """)
    int registerStorageProbe(@Param("probe") String probe, @Param("digest") String digest, @Param("store") String store);

    @Update("UPDATE pm_agent_memory_operation SET created_at=CURRENT_TIMESTAMP WHERE agent_id='@STORE' AND operation_id=#{id}")
    int refreshStorageProbe(String id);

    @Select("SELECT CURRENT_TIMESTAMP")
    LocalDateTime memoryDatabaseTime();

    @Delete("DELETE FROM pm_agent_memory_operation WHERE agent_id='@STORE' AND operation_id=#{operationId} AND created_at=#{createdAt}")
    int expireStorageProbe(Operation probe);

    @Delete("DELETE FROM pm_agent_memory_operation WHERE agent_id='@STORE' AND operation_id=#{id}")
    int releaseStorageProbe(String id);

    @Select("SELECT " + OPERATION + " FROM pm_agent_memory_operation WHERE agent_id=#{agentId} AND actor_id=#{actorId}"
            + " AND operation=#{operation} AND request_key=#{requestKey}")
    Operation memoryOperation(@Param("agentId") String agentId, @Param("actorId") long actorId,
                              @Param("operation") String operation, @Param("requestKey") String requestKey);

    @Select("SELECT " + OPERATION + " FROM pm_agent_memory_operation WHERE agent_id=#{agentId} AND operation_id=#{id}")
    Operation memoryOperationById(@Param("agentId") String agentId, @Param("id") String id);

    @Select("SELECT " + OPERATION + " FROM pm_agent_memory_operation WHERE agent_id=#{agentId} AND "
            + "operation='MIGRATION_PLAN' AND state IN ('APPLIED','ROLLED_BACK') ORDER BY created_at DESC")
    List<Operation> appliedMemoryPlans(String agentId);

    @Update("""
            UPDATE pm_agent_memory_operation SET state=#{state}, plan_ref=#{planRef}, result_ref=#{resultRef},
                version_id=#{versionId} WHERE operation_id=#{operationId} AND agent_id=#{agentId}
            """)
    int updateMemoryOperation(Operation operation);

    @Delete("DELETE FROM pm_agent_memory_context WHERE conversation_id=#{id}")
    void deleteConversationMemoryContexts(String id);

    @Delete("DELETE FROM pm_agent_memory_binding WHERE conversation_id=#{id}")
    void deleteConversationMemoryBinding(String id);

    @Delete("DELETE FROM pm_agent_memory_context WHERE agent_id=#{id}")
    void deleteAgentMemoryContexts(String id);

    @Delete("DELETE FROM pm_agent_memory_binding WHERE agent_id=#{id}")
    void deleteAgentMemoryBindings(String id);

    @Delete("DELETE FROM pm_agent_memory_grant WHERE source_agent_id=#{id} OR target_agent_id=#{id}")
    void deleteMemoryGrants(String id);

    @Delete("DELETE FROM pm_agent_memory_operation WHERE agent_id=#{id}")
    void deleteMemoryOperations(String id);

    @Delete("DELETE FROM pm_agent_memory_version WHERE agent_id=#{id}")
    void deleteMemoryVersions(String id);

    @Delete("DELETE FROM pm_agent_memory_head WHERE agent_id=#{id}")
    void deleteMemoryHead(String id);
}
