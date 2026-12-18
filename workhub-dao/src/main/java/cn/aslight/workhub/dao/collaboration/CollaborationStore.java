package cn.aslight.workhub.dao.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 与现有 MyBatis 共用连接及事务。可更新读使用主键加锁，动态 SQL 只拼服务端固定片段。 */
@Repository
public class CollaborationStore {
    public final JdbcTemplate db;
    public final NamedParameterJdbcTemplate named;
    private final Map<Class<?>, DataClassRowMapper<?>> mappers = new ConcurrentHashMap<>();

    public CollaborationStore(JdbcTemplate db) {
        this.db = db;
        this.named = new NamedParameterJdbcTemplate(db);
    }

    @SuppressWarnings("unchecked")
    public <T> DataClassRowMapper<T> mapper(Class<T> type) {
        return (DataClassRowMapper<T>) mappers.computeIfAbsent(type, DataClassRowMapper::newInstance);
    }

    public <T> List<T> list(Class<T> type, String sql, Object... args) {
        return db.query(sql, mapper(type), args);
    }

    public <T> T one(Class<T> type, String sql, Object... args) {
        var rows = list(type, sql, args);
        return org.springframework.dao.support.DataAccessUtils.singleResult(rows);
    }

    public String value(String sql, Object... args) {
        return org.springframework.dao.support.DataAccessUtils.singleResult(db.queryForList(sql, String.class, args));
    }

    public long count(String sql, Object... args) {
        return Objects.requireNonNull(db.queryForObject(sql, Long.class, args));
    }

    public Team team(String id, boolean lock) {
        return one(Team.class, "select * from pm_collab_team where id=?" + lock(lock), id);
    }

    public Plan plan(String id, boolean lock) {
        return one(Plan.class, "select * from pm_collab_plan where id=?" + lock(lock), id);
    }

    public Item item(String id, boolean lock) {
        return one(Item.class, "select * from pm_collab_item where id=?" + lock(lock), id);
    }

    public Attempt attempt(String id, boolean lock) {
        return id == null ? null : one(Attempt.class, "select * from pm_collab_attempt where id=?" + lock(lock), id);
    }

    public Artifact artifact(String id) {
        return id == null ? null : one(Artifact.class, "select * from pm_collab_artifact where id=?", id);
    }

    public Attempt forRun(String runId) {
        return one(Attempt.class, """
            select a.* from pm_collab_attempt a join pm_collab_run_link l on l.attempt_id=a.id
            where l.run_id=?
            """, runId);
    }

    private String lock(boolean lock) { return lock ? " for update" : ""; }
}
