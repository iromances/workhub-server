package cn.aslight.workhub.dao.collaboration;

import cn.aslight.workhub.model.collaboration.A2a.*;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** REQ-79894896：与协作存储同一做法，记录经构造器按列名映射。可更新读使用主键加锁，SQL 只拼服务端固定片段。 */
@Repository
public class A2aStore {
    public final JdbcTemplate db;
    private final Map<Class<?>, DataClassRowMapper<?>> mappers = new ConcurrentHashMap<>();

    public A2aStore(JdbcTemplate db) {
        this.db = db;
    }

    @SuppressWarnings("unchecked")
    public <T> DataClassRowMapper<T> mapper(Class<T> type) {
        return (DataClassRowMapper<T>) mappers.computeIfAbsent(type, DataClassRowMapper::newInstance);
    }

    /** 记录按构造器映射；String 这类标量没有可用的构造器映射，按单列读取。 */
    @SuppressWarnings("unchecked")
    public <T> List<T> list(Class<T> type, String sql, Object... args) {
        if (String.class.equals(type)) return (List<T>) db.queryForList(sql, String.class, args);
        return db.query(sql, mapper(type), args);
    }

    public <T> T one(Class<T> type, String sql, Object... args) {
        return org.springframework.dao.support.DataAccessUtils.singleResult(list(type, sql, args));
    }

    public String value(String sql, Object... args) {
        return org.springframework.dao.support.DataAccessUtils.singleResult(db.queryForList(sql, String.class, args));
    }

    public long count(String sql, Object... args) {
        return Objects.requireNonNull(db.queryForObject(sql, Long.class, args));
    }

    public Service service(String id, boolean lock) {
        return id == null ? null : one(Service.class, "select * from pm_a2a_service where id=?" + lock(lock), id);
    }

    public Service serviceByCode(String code) {
        return code == null ? null : one(Service.class, "select * from pm_a2a_service where service_code=?", code);
    }

    public Service serviceByAgent(String agentId, boolean lock) {
        return agentId == null ? null : one(Service.class, "select * from pm_a2a_service where agent_id=?" + lock(lock), agentId);
    }

    public Skill skill(String serviceId, String skillId, boolean lock) {
        return one(Skill.class, "select * from pm_a2a_skill where service_id=? and skill_id=?" + lock(lock), serviceId, skillId);
    }

    public Credential credential(String id, boolean lock) {
        return id == null ? null : one(Credential.class, "select * from pm_a2a_credential where id=?" + lock(lock), id);
    }

    public Credential credentialByHash(String tokenHash) {
        return tokenHash == null ? null : one(Credential.class, "select * from pm_a2a_credential where token_hash=?", tokenHash);
    }

    public CredentialService access(String credentialId, String serviceId, boolean lock) {
        return one(CredentialService.class, "select * from pm_a2a_credential_service where credential_id=? and service_id=?" + lock(lock),
                credentialId, serviceId);
    }

    public Task task(String id, boolean lock) {
        return id == null ? null : one(Task.class, "select * from pm_a2a_task where id=?" + lock(lock), id);
    }

    /** 只读取当前有效轮次的放行清单，避免在每次工具调用时读取任务的输入与结果。 */
    public String activeTaskTools(String taskId, String runId, String agentId, String operator) {
        return value("""
                select s.allowed_tools_json from pm_a2a_task t
                join pm_a2a_service s on s.id=t.service_id
                where t.id=? and coalesce(t.retry_run_id,t.run_id)=?
                  and t.status in ('SUBMITTED','WORKING') and t.cancel_requested=false and t.timed_out=false
                  and s.enabled=true and s.agent_id=? and s.operator_user=?
                """, taskId, runId, agentId, operator);
    }

    public Task taskByRun(String runId) {
        return runId == null ? null : one(Task.class, "select * from pm_a2a_task where run_id=?", runId);
    }

    public Task taskByRetryRun(String runId) {
        return runId == null ? null : one(Task.class, "select * from pm_a2a_task where retry_run_id=?", runId);
    }

    public Grant grant(String id, boolean lock) {
        return id == null ? null : one(Grant.class, "select * from pm_a2a_delegation_grant where id=?" + lock(lock), id);
    }

    public Grant grant(String peerId, String agentId, boolean lock) {
        return one(Grant.class, "select * from pm_a2a_delegation_grant where peer_id=? and agent_id=?" + lock(lock), peerId, agentId);
    }

    public Delegation delegation(String id, boolean lock) {
        return id == null ? null : one(Delegation.class, "select * from pm_a2a_delegation where id=?" + lock(lock), id);
    }

    /** 某个对端上的全部委派授权，建立时间早的在前。 */
    public List<Grant> grants(String peerId) {
        return peerId == null ? List.of() : list(Grant.class, "select * from pm_a2a_delegation_grant where peer_id=? order by created_at,id", peerId);
    }

    /** 某员工发起的委派，最近创建的在前；status 为空时不限状态。limit 只接受服务端给出的整数。 */
    public List<Delegation> delegations(String agentId, String status, int limit) {
        return status == null
                ? list(Delegation.class, "select * from pm_a2a_delegation where agent_id=? order by created_at desc,id desc limit " + limit, agentId)
                : list(Delegation.class, "select * from pm_a2a_delegation where agent_id=? and status=? order by created_at desc,id desc limit " + limit,
                        agentId, status);
    }

    private String lock(boolean lock) { return lock ? " for update" : ""; }
}
