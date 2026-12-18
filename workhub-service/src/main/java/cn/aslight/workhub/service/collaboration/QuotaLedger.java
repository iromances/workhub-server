package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

@Service
public class QuotaLedger {
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;

    public QuotaLedger(CollaborationCommands cmd, CollaborationAccess acl) {
        this.cmd = cmd;
        this.db = cmd.store;
        this.acl = acl;
    }

    public record Price(String currency,String version,java.math.BigDecimal perSecond) {}
    private record Entry(String teamId,String periodKey,String pool,long seconds,String entryType) {}

    private List<Entry> entries(String attempt) {
        return db.list(Entry.class,"select * from pm_collab_ledger where attempt_id=? order by created_at,id for update",attempt);
    }

    public void reserve(String attempt,ZoneId zone,long seconds) {
        if(!cmd.switches.enabled() || !cmd.switches.governance()) throw denied();
        require(seconds>0 && seconds<=86400,"预留时长无效");
        cmd.transaction(()->{
            var a=db.attempt(attempt,true);
            if(a==null || a.terminal()) throw conflict("执行无效");
            var i=db.item(a.itemId(),false);
            var old=entries(attempt);
            if(!old.isEmpty()) {
                if(old.stream().anyMatch(e->!e.entryType.equals("RESERVE") || e.seconds!=seconds)) throw conflict("预留内容已变化或已结清");
                return null;
            }
            var parents=new HashMap<String,String>();
            for(var t:db.list(Team.class,"select * from pm_collab_team")) parents.put(t.id(),t.parentId());
            var pool=i.dueId()==null || "REVIEW".equals(a.purpose())?"NORMAL":"GUARANTEED";
            for(var team:Organization.path(parents,i.teamId())) {
                acl.active(team,true);
                var period=YearMonth.from(instant(cmd.now()).atZone(OrganizationChanges.zone(cmd,team,zone))).toString();
                if(db.db.update("""
                    update pm_collab_quota set reserved_runs=reserved_runs+1,reserved_seconds=reserved_seconds+?
                    where team_id=? and period_key=? and pool=? and used_runs+reserved_runs<max_runs
                    and used_seconds+reserved_seconds+?<=max_seconds
                    """,seconds,team,period,pool,seconds)!=1) throw new Rejected(429,"额度不足或尚未配置");
                db.db.update("""
                    insert into pm_collab_ledger(id,attempt_id,team_id,period_key,pool,entry_type,seconds,created_at)
                    values(?,?,?,?,?,'RESERVE',?,?)
                    """,id(),attempt,team,period,pool,seconds,cmd.now());
            }
            return null;
        });
    }

    /** null 为未知用量，保留预留。未启动必须显式确认。 */
    public void settle(String attempt,boolean started,Long actual,Price price) {
        if(actual==null) return;
        require(actual>=0 && (started || actual==0),"用量无效");
        if(price!=null) require(price.currency.matches("[A-Z]{3}") && price.perSecond.signum()>=0 &&
                !price.version.isBlank(),"价格无效");
        cmd.transaction(()->{
            if(db.attempt(attempt,true)==null) throw hidden();
            var all=entries(attempt);
            if(all.isEmpty()) throw conflict("尚未预留");
            var kind=started?"SETTLE":"RELEASE";
            for(var e:all) if(!e.entryType.equals("RESERVE")) {
                if(e.seconds!=actual || !kind.equals(e.entryType)) throw conflict("已有不同结算回执");
                return null;
            }
            var amount=price==null?null:price.perSecond.multiply(java.math.BigDecimal.valueOf(actual))
                    .setScale(6,java.math.RoundingMode.HALF_UP);
            for(var e:all) {
                changed(db.db.update("""
                    update pm_collab_quota set reserved_runs=reserved_runs-1,reserved_seconds=reserved_seconds-?,
                    used_runs=used_runs+?,used_seconds=used_seconds+? where team_id=? and period_key=? and pool=?
                    and reserved_runs>0 and reserved_seconds>=?
                    """,e.seconds,started?1:0,actual,e.teamId,e.periodKey,e.pool,e.seconds));
                db.db.update("""
                    insert into pm_collab_ledger(id,attempt_id,team_id,period_key,pool,entry_type,seconds,currency,amount,price_version,created_at)
                    values(?,?,?,?,?,?,?,?,?,?,?)
                    """,id(),attempt,e.teamId,e.periodKey,e.pool,kind,actual,price==null?null:price.currency,
                        amount,price==null?null:price.version,cmd.now());
            }
            var item=db.item(db.attempt(attempt,false).itemId(),false);
            cmd.publish("USAGE_SETTLED",item,"system",id(),Map.of("attemptId",attempt),attempt);
            return null;
        });
    }
}
