package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import java.util.function.Function;
import java.util.function.Supplier;

/** 操作收据、状态、审计和待投递事件同事务提交。先鉴权、再检查收据，只有首次请求才比较版本。 */
@Service
public class CollaborationCommands {
    final CollaborationStore store;
    final CollaborationSwitches switches;
    final ObjectMapper json;
    final TransactionTemplate tx;
    private final Clock clock;

    @Autowired
    public CollaborationCommands(CollaborationStore store, CollaborationSwitches switches, ObjectMapper json,
                                 PlatformTransactionManager transactions) {
        this(store, switches, json, transactions, Clock.systemUTC());
    }

    CollaborationCommands(CollaborationStore store, CollaborationSwitches switches, ObjectMapper json,
                          PlatformTransactionManager transactions, Clock clock) {
        this.store = store;
        this.switches = switches;
        this.json = json;
        this.tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.clock = clock;
    }

    LocalDateTime now() { return utc(clock.instant()); }
    String encode(Object value) { return json.writeValueAsString(value); }
    List<String> strings(String encoded) { return List.of(json.readValue(encoded, String[].class)); }
    <T> T transaction(Supplier<T> task) { return tx.execute(status -> task.get()); }

    public record Target(String team, String item) {}
    private record Receipt(String principalRef, String actionCode, String targetId, String requestKey,
                           String contentHash, String resultJson) {}

    Result run(Subject who, String action, String target, Command body, Supplier<Target> authorize,
               Function<String, Result> apply) {
        switches.requireEnabled();
        String requestKey = text(body.requestKey(), 100);
        String fingerprint = hash(encode(body));
        String key = hash(encode(List.of(who.ref(), action, target, requestKey)));
        return transaction(() -> {
            var object = authorize.get();
            var time = now();
            store.db.update("""
                insert into pm_collab_command(key_hash,principal_ref,action_code,target_id,request_key,content_hash,created_at)
                values(?,?,?,?,?,?,?) on duplicate key update key_hash=key_hash
                """, key, who.ref(), action, target, requestKey, fingerprint, time);
            var receipt = store.one(Receipt.class, "select * from pm_collab_command where key_hash=? for update", key);
            if (!receipt.principalRef.equals(who.ref()) || !receipt.actionCode.equals(action)
                    || !receipt.targetId.equals(target) || !receipt.requestKey.equals(requestKey)
                    || !receipt.contentHash.equals(fingerprint)) throw conflict("同一请求键的内容已变化");
            if (receipt.resultJson != null) return json.readValue(receipt.resultJson, Result.class);
            var result = apply.apply(id());
            changed(store.db.update("update pm_collab_command set result_json=? where key_hash=?", encode(result), key));
            audit(result.traceId(), object.team == null ? result.id() : object.team,
                    object.item, who.ref(), action, result.id(), result.version(), result.status());
            return result;
        });
    }

    void audit(String trace, String team, String item, String actor, String action, String target,
               long version, String outcome) {
        store.db.update("""
            insert into pm_collab_audit(id,trace_id,team_id,item_id,actor_ref,action_code,target_id,version,outcome,created_at)
            values(?,?,?,?,?,?,?,?,?,?)
            """, id(), trace, team, item, actor, action, target, version, outcome, now());
    }

    void publish(String type, Item item, String actor, String trace, Object payload, String unique) {
        event(type, item.id(), item.version(), item.teamId(), item.id(), actor, trace, payload, unique);
    }

    void event(String type, String aggregate, long version, String team, String item, String actor, String trace,
               Object payload, String unique) {
        var now = now();
        store.db.update("""
            insert into pm_collab_outbox(id,event_type,aggregate_id,aggregate_version,team_id,item_id,
                actor_ref,trace_id,payload,dedupe_key,available_at,created_at)
            values(?,?,?,?,?,?,?,?,?,?,?,?) on duplicate key update dedupe_key=dedupe_key
            """, id(), type, aggregate, version, team, item, actor, trace, encode(payload),
                hash(encode(List.of(type, aggregate, unique))), now, now);
    }
}
