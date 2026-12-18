package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

/** 只统计可见事项。锁内提交时再读一次，版本、执行或回执变化均使预览失效。 */
final class StopImpact {
    static Map<String,Object> read(CollaborationCommands cmd,CollaborationAccess acl,Subject who,
                                   String team,String plan,long version) {
        var args=new HashMap<String,Object>();
        args.put("team",team);
        args.put("plan",plan);
        var rows=cmd.store.named.queryForList("""
            select i.id,i.version,a.status,a.finished_at,w.status receipt,
                ((a.started_at is not null or a.status in ('RUNNING','SENDING','UNKNOWN')) and a.finished_at is null) running,
                ((l.attempt_id is not null or a.status in ('UNKNOWN','SENDING')) and a.finished_at is null) unsettled,
                (i.status='PLANNED' and d.trigger_at>:at and d.state='PLANNED') future_window
            from pm_collab_item i left join pm_collab_due d on d.id=i.due_id
            left join pm_collab_attempt a on a.id=i.attempt_id
            left join pm_collab_remote_link l on l.attempt_id=a.id
            left join pm_collab_watch w on w.attempt_id=a.id
            where i.team_id=:team and (:plan is null or d.plan_id=:plan) and i.closed_at is null and
            """+acl.visibleSql(who,"VIEW",args)+" order by i.id",args);
        var data=fields("version",version,"pending",rows.size());
        for(String field:List.of("running","unsettled","future_window"))
            data.put(field,rows.stream().filter(row->"1".equals(String.valueOf(row.get(field))) ||
                    Boolean.TRUE.equals(row.get(field))).count());
        data.put("impactKey",hash(cmd.encode(Arrays.asList(who.ref(),team,plan,version,rows))));
        return data;
    }

    static void check(Map<String,Object> preview,String key) {
        if(!preview.get("impactKey").equals(key)) throw conflict("影响范围已改变，请重新预览");
    }
}
