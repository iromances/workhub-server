package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

/** 原工单已持行锁，在相同事务内使与当前交付不一致的研发、测试证明失效。 */
@Service
public class TicketBaselineGuard {
    private final CollaborationCommands cmd;
    public TicketBaselineGuard(CollaborationCommands cmd) { this.cmd=cmd; }

    public void invalidate(IterationTicketEntity ticket) {
        if (!cmd.switches.enabled() || !cmd.switches.assistance()) return;
        String ref=ticket.getId().toString();
        var db=cmd.store;
        var proof=db.value("""
            select proof from pm_collab_handoff where ticket_id=? and phase='TICKET_DEV'
            and expired_at is null for update
            """,ref);
        if(proof==null) return;
        var rows=cmd.json.readTree(proof);
        if(rows.isArray()) for(var delivery:rows) {
            if(delivery.path("verified").asBoolean(false)
                    && delivery.path("sha").asText("").equals(ticket.getCommitSha())
                    && delivery.path("branch").asText("").equals(ticket.getBranchName())
                    && delivery.path("mr").asText("").equals(ticket.getMrUrl())) return;
        }
        for(var item:db.db.queryForList("select item_id from pm_collab_handoff where ticket_id=? and expired_at is null",
                String.class,ref)) {
            var row=db.item(item,true);
            db.db.update("update pm_collab_handoff set expired_at=? where item_id=? and expired_at is null",cmd.now(),item);
            changed(db.db.update("update pm_collab_item set version=version+1,updated_at=? where id=?",cmd.now(),item));
            cmd.audit(id(),row.teamId(),row.id(),"ticket","EXPIRE_BASELINE",ref,row.version()+1,"EXPIRED");
        }
    }
}
