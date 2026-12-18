package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

@Service
public class PatrolQueries {
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;

    public PatrolQueries(CollaborationCommands cmd, CollaborationAccess acl) {
        this.cmd = cmd;
        this.db = cmd.store;
        this.acl = acl;
    }

    private static final String RISK = """
            (i.status='ESCALATED' or exists(select 1 from pm_collab_artifact f
            where f.id=i.active_artifact_id and f.state='READY' and
            (json_extract(f.snapshot,'$.findingCount')>0 or json_search(f.snapshot,'one','FAIL',null,'$.checks.*') is not null)))
            """;
    private static final String DUE = " and i.original_due_at<=:at and not(i.status='CANCELED' and i.closed_at<i.original_due_at)";

    public Page<Map<String,Object>> list(Subject who, String teamId, String status, int page, int size) {
        return list(who,teamId,status,page,size,Map.of());
    }

    public Page<Map<String,Object>> list(Subject who,String teamId,String status,int page,int size,Map<String,String> filters) {
        var args = new HashMap<String,Object>();
        var sql = " from pm_collab_item i where "+acl.visibleSql(who,"VIEW",args);
        if (teamId!=null) { sql+=" and i.team_id=:team"; args.put("team",text(teamId,36)); }
        if (status!=null) { sql+=" and i.status=:status"; args.put("status",text(status,24)); }
        for(var f:Map.of("businessLineCode","line_code","environmentCode","env_code","kind","kind",
                "agentId","assignee_agent_id","reviewState","review_state").entrySet()) {
            if(filters.containsKey(f.getKey())) {
                sql+=" and i."+f.getValue()+"=:"+f.getKey();
                args.put(f.getKey(),text(filters.get(f.getKey()),100));
            }
        }
        for(String edge:List.of("from","to")) if(filters.containsKey(edge)) {
            try { args.put(edge+"At",utc(Instant.parse(filters.get(edge)))); }
            catch(DateTimeException bad) { throw invalid("时间范围无效"); }
            sql+=" and i.original_due_at"+(edge.equals("from")?">=":"<")+":"+edge+"At";
        }
        if(filters.containsKey("metric")) {
            sql+=DUE;
            sql+=switch(filters.get("metric")) {
                case "due" -> "";
                case "delivered" -> " and i.first_delivered_at is not null";
                case "pending" -> " and i.review_state='PENDING'";
                case "missing" -> " and i.first_delivered_at is null";
                case "risk" -> " and "+RISK;
                default -> throw invalid("统计口径无效");
            };
        }
        if(filters.containsKey("overdue")) {
            require(Set.of("true","false").contains(filters.get("overdue")),"逾期参数无效");
            sql+=" and "+("false".equals(filters.get("overdue"))?"not ":"")+
                    "(i.closed_at is null and i.due_at<:at and i.review_state<>'PENDING')";
        }
        args.put("start",offset(page,size));
        args.put("size",size);
        var total = db.named.queryForObject("select count(*)"+sql,args,Long.class);
        var rows = db.named.query("select i.*"+sql+" order by i.updated_at desc,i.id desc limit :size offset :start",
                args,db.mapper(Item.class));
        var headers=headers(who,rows);
        return new Page<>(headers,total,page,size);
    }

    private List<Map<String,Object>> headers(Subject who,List<Item> rows) {
        if(rows.isEmpty()) return List.of();
        var args=new HashMap<String,Object>();
        String view=acl.visibleSql(who,"VIEW",args).replace(":action", "'VIEW'");
        String assign=acl.visibleSql(who,"ASSIGN",args).replace(":action", "'ASSIGN'");
        String take=acl.visibleSql(who,"TAKEOVER",args).replace(":action", "'TAKEOVER'");
        args.put("ids",rows.stream().map(Item::id).toList());
        boolean operate=!who.delegated() && acl.login(who,false).has("agent:task:operate");
        var mapped=new HashMap<String,Map<String,Object>>();
        String sql="""
            select i.id,a.status,case when i.status='ESCALATED' then
                case when i.taken_by is null and team.takeover_user=:actorId and %s then 'takeover' end
                when %s then 'escalations' end operation
            from pm_collab_item i join pm_collab_team team on team.id=i.team_id
            left join pm_collab_attempt a on a.id=i.attempt_id where i.id in (:ids) and %s
            """.formatted(take,assign,view);
        for(var row:db.named.queryForList(sql,args)) mapped.put((String)row.get("id"),row);
        var result=new ArrayList<Map<String,Object>>();
        for(var i:rows) {
            var row=mapped.get(i.id());
            if(row==null) continue;
            var data=header(i,(String)row.get("status"));
            var action=row.get("operation");
            data.put("allowedActions",operate && action!=null && !i.closed() && !"CANCEL_PENDING".equals(i.status())
                    ?List.of(action):List.of());
            result.add(data);
        }
        return result;
    }

    public Map<String,Object> overview(Subject who,String team,Instant from,Instant to) {
        var args=new HashMap<String,Object>();
        var where=acl.visibleSql(who,"VIEW",args);
        if(team!=null) { where+=" and i.team_id=:team";args.put("team",text(team,36)); }
        var plans=db.named.queryForObject("select count(*) from pm_collab_plan i where i.enabled and "+where,args,Long.class);
        var end=to==null?cmd.now().plusNanos(1000):utc(to);
        var start=from==null?end.minusDays(1):utc(from);
        require(end.isAfter(start),"时间区间无效");
        args.put("since",start);
        args.put("until",end);
        var result=db.named.queryForMap("""
                select count(*) due,count(first_delivered_at) delivered,
                count(case when review_state='PENDING' then 1 end) pending,
                count(case when first_delivered_at is null then 1 end) missing,
                count(case when status='ESCALATED' then 1 end) escalated,
                count(case when kind='SPECIAL_INSPECTION' then 1 end) special,
                count(case when %s then 1 end) risk
                from pm_collab_item i where i.original_due_at>=:since and i.original_due_at<:until and i.original_due_at<=:at
                and not(i.status='CANCELED' and i.closed_at<i.original_due_at) and
                """.formatted(RISK)+where,args);
        result.put("from",instant(start));
        result.put("to",instant(end));
        result.put("plans",plans);
        return result;
    }

    private Map<String,Object> header(Item i) {
        var attempt = db.attempt(i.attemptId(),false);
        return header(i,attempt==null?null:attempt.status());
    }

    private Map<String,Object> header(Item i,String state) {
        return fields("id",i.id(),"version",i.version(),"teamId",i.teamId(),"scope",i.scope(),"kind",i.kind(),
                "objective",i.objective(),"priority",i.priority(),"reviewState",i.reviewState(),"status",i.status(),
                "attemptState",state==null?"PLANNED":state,"assigneeAgentId",i.assigneeAgentId(),
                "reviewerAgentId",i.reviewerAgentId(),"originalDueAt",i.originalDueAt(),"dueAt",i.dueAt(),
                "firstDeliveredAt",i.firstDeliveredAt(),"activeArtifactId",i.activeArtifactId(),
                "overdue",!i.closed() && i.dueAt().isBefore(cmd.now()) && !"PENDING".equals(i.reviewState()),
                "late",i.firstDeliveredAt()!=null && i.firstDeliveredAt().isAfter(i.originalDueAt()));
    }

    public List<Map<String,Object>> ticketLinks(Subject who,long ticket) {
        return ticketLinks(who,ticket,PortalWindow.all());
    }

    public List<Map<String,Object>> ticketLinks(Subject who,long ticket,PortalWindow window) {
        if(!cmd.switches.enabled() || !cmd.switches.assistance() || who.delegated()) return List.of();
        acl.login(who,false).require("demand:ticket:view");
        var params=new HashMap<String,Object>();
        params.put("ticket",ticket);
        params.put("ref",Long.toString(ticket));
        return window.rows(db,"""
                select distinct i.id,i.updated_at,i.kind,i.objective,i.status,h.phase,h.expired_at from pm_iteration_ticket t
                join pm_collab_item i on i.line_code=t.business_line_code
                left join pm_collab_handoff h on h.item_id=i.id and h.ticket_id=:ref
                where t.id=:ticket and (h.id is not null or (i.env_code=t.environment_code and exists(
                    select 1 from pm_collab_run_link l join pm_collab_disposition d on d.run_id=l.run_id
                    where l.item_id=i.id and d.ticket_id=t.id))) and
                """+acl.visibleSql(who,"VIEW",params)+" order by i.updated_at desc,i.id desc",params);
    }

    public Map<String,Object> detail(Subject who, String id) {
        var i = acl.visible(who,id,false);
        var data = header(i);
        data.put("holdEvidence",i.holdEvidence());
        data.put("canHold",!who.delegated() && acl.login(who,false).has("agent:manage")
                && acl.login(who,false).has("agent:task:operate") && acl.allowed(who,i.teamId(),i.scope(),"MANAGE"));
        if ("REMOTE_CHECK".equals(i.kind()) && cmd.switches.a2a() && acl.allowed(who,i.teamId(),i.scope(),"REMOTE"))
            data.put("remoteTasks",db.db.queryForList("""
                    select l.attempt_id,l.peer_id,l.task_id,w.status watch_status,
                           case when w.status='ACTIVE' then w.next_at end next_at
                    from pm_collab_remote_link l left join pm_collab_watch w on w.attempt_id=l.attempt_id
                    where l.item_id=? order by l.sequence_no
                    """,id));
        if (i.dueId()!=null) data.put("windowState",db.value("select state from pm_collab_due where id=?",i.dueId()));
        if (acl.login(who,false).has("demand:ticket:view") && !who.delegated() && i.kind().endsWith("INSPECTION")
                && db.count("select count(*) from pm_collab_run_link l join pm_collab_disposition d on d.run_id=l.run_id where l.item_id=? and d.ticket_id is not null",id)>0) {
            data.put("tickets",db.db.queryForList("""
                select distinct cast(t.id as char) id,t.ticket_no,t.status from pm_collab_run_link l
                join pm_collab_disposition d on d.run_id=l.run_id
                join pm_iteration_ticket t on t.id=d.ticket_id
                where l.item_id=? and t.business_line_code=? and t.environment_code=?
                """,id,i.lineCode(),i.envCode()));
        }
        data.put("requiredChecks",cmd.strings(i.checksJson()));
        data.put("window",new Window(instant(i.windowFrom()),instant(i.windowTo())));
        data.put("attempts",db.list(Attempt.class,"select * from pm_collab_attempt where item_id=? order by sequence_no",id)
                .stream().map(a->fields("id",a.id(),"sequenceNo",a.sequenceNo(),"status",a.status(),
                        "agentId",a.agentId(),"dueAt",a.dueAt(),"finishedAt",a.finishedAt())).toList());
        data.put("artifacts",artifacts(who,id));
        if (i.parentId()!=null) {
            var parent=db.item(i.parentId(),false);
            if (parent!=null && acl.allowed(who,parent.teamId(),parent.scope(),"VIEW")) data.put("parentId",parent.id());
        }
        var children=new HashMap<String,Object>();
        children.put("parent",id);
        data.put("children",headers(who,db.named.query("select i.* from pm_collab_item i where i.parent_id=:parent and "+
                acl.visibleSql(who,"VIEW",children)+" order by i.created_at,i.id",children,db.mapper(Item.class))));
        if (cmd.switches.assistance() && Set.of("DEV_REVIEW","TEST_CHECK").contains(i.kind()))
            data.put("expired",db.count("select count(*) from pm_collab_handoff where item_id=? and expired_at is not null",id)>0);
        var actions = new ArrayList<String>();
        if (!i.closed() && !i.status().equals("CANCEL_PENDING") && acl.login(who,false).has("agent:task:operate")) {
            if (i.status().equals("ESCALATED")) {
                if (i.takenBy()==null && !who.delegated() && who.user().equals(db.team(i.teamId(),false).takeoverUser())
                        && acl.allowed(who,i.teamId(),i.scope(),"TAKEOVER")) actions.add("takeover");
                if (acl.takeoverOwner(who,i)) {
                    var attempt=db.attempt(i.attemptId(),false);
                    if (attempt!=null && !attempt.terminal() && "REMOTE".equals(attempt.purpose())
                            && !"QUEUED".equals(attempt.status())) {
                        if (data.containsKey("remoteTasks")) data.put("canReconcileRemote",true);
                    } else actions.add("resolutions");
                }
            } else {
                if ("PENDING".equals(i.reviewState()) && acl.allowed(who,i.teamId(),i.scope(),"REVIEW"))
                    actions.add("reviews");
                if (acl.allowed(who,i.teamId(),i.scope(),"ASSIGN")) {
                    actions.addAll(List.of("cancel","escalations"));
                    var a = db.attempt(i.attemptId(),false);
                    if (a!=null && a.terminal() && !"PENDING".equals(i.reviewState())) actions.add("assignments");
                }
            }
        }
        if (cmd.switches.assistance() && !i.closed() && !"CANCEL_PENDING".equals(i.status())
                && acl.login(who,false).has("agent:task:operate") && acl.allowed(who,i.teamId(),i.scope(),"ASSIST")) {
            var args=new HashMap<String,Object>();
            args.put("line",i.lineCode());
            args.put("env",i.envCode());
            args.put("current",i.teamId());
            String sql="""
                select i.team_id from (select id team_id,:line line_code,:env env_code from pm_collab_team where id<>:current) i
                where
                """+acl.visibleSql(who,"ASSIST",args);
            data.put("assistTargets",db.named.queryForList(sql,args,String.class));
        }
        data.put("linkedTickets",data.getOrDefault("tickets",List.of()));
        var active=db.artifact(i.activeArtifactId());
        data.put("gaps",active==null || !"READY".equals(active.state())?List.of():cmd.strings(active.gapsJson()));
        data.put("allowedActions",actions);
        return data;
    }

    public List<Map<String,Object>> artifacts(Subject who,String key) {
        return artifacts(who,key,PortalWindow.all()).stream().sorted(Comparator.comparingInt(row->((Number)row.get("version")).intValue())).toList();
    }

    public List<Map<String,Object>> artifacts(Subject who,String key,PortalWindow window) {
        acl.visible(who,key,false);
        var artifacts=window.rows(db,"""
                select * from pm_collab_artifact where item_id=:item and state='READY'
                order by delivered_at desc,id desc
                """,Map.of("item",key),db.mapper(Artifact.class));
        if(artifacts.isEmpty()) return List.of();
        var decisions=new HashMap<String,Map<String,Object>>();
        for(var row:db.named.queryForList("""
                select artifact_id,decision,reason from pm_collab_review where artifact_id in (:ids)
                """,Map.of("ids",artifacts.stream().map(Artifact::id).toList())))
            decisions.put((String)row.get("artifact_id"),row);
        return artifacts.stream().map(a->view(who,a,decisions.getOrDefault(a.id(),Map.of()))).toList();
    }

    public Map<String,Object> artifact(Subject who,String key) {
        var a = db.artifact(key);
        if (a==null || !"READY".equals(a.state())) throw hidden();
        acl.visible(who,a.itemId(),false);
        return view(who,a,db.db.queryForList("select decision,reason from pm_collab_review where artifact_id=?",key).stream().findFirst().orElse(Map.of()));
    }

    private Map<String,Object> view(Subject who,Artifact a,Map<String,Object> decision) {
        if (a.snapshot()==null || !hash(a.snapshot()).equals(a.contentHash())) throw conflict("成果摘要校验失败");
        var snapshot=cmd.json.readTree(a.snapshot());
        if (Set.of("DEV_REVIEW","TEST_CHECK").contains(a.purpose()) && !acl.login(who,false).has("demand:ticket:view"))
            snapshot=cmd.json.readTree("{\"checks\":{},\"findingCount\":0}");
        return fields("id",a.id(),"version",a.versionNo(),"previousId",a.previousId(),"hash",a.contentHash(),
                "snapshot",snapshot,"gaps",cmd.strings(a.gapsJson()),"deliveredAt",a.deliveredAt(),
                "decision",decision.get("decision"),
                "reason",decision.get("reason"));
    }

    public Result digest(Subject who,DigestInput in) {
        return cmd.run(who,"DIGEST",in.teamId(),in,()->{
            acl.login(who,true);
            acl.active(in.teamId(),true);
            if (who.delegated() || db.count("""
                select count(*) from pm_collab_grant_scope g join pm_collab_team t on t.id=g.team_id
                where g.team_id=? and g.revision=t.version and g.subject_type='USER' and g.subject_id=?
                and g.action_code='DIGEST' and g.revoked_at is null and g.valid_until>?
                """,in.teamId(),who.user(),cmd.now())==0) throw denied();
            return new CollaborationCommands.Target(in.teamId(),null);
        }, trace -> {
            var cutoff = utc(in.cutoffAt());
            require(!cutoff.isAfter(cmd.now()),"不能预判未来交付");
            return snapshot(who,in.teamId(),cutoff,in.reason(),trace);
        });
    }

    private Result snapshot(Subject who,String team,LocalDateTime cutoff,String reason,String trace) {
            var zone=OrganizationChanges.zone(cmd,team,ZoneId.of("Asia/Shanghai"));
            var start=instant(cutoff).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant();
            var facts = db.list(Item.class,"""
                select * from pm_collab_item where team_id=? and original_due_at>=? and original_due_at<=? and created_at<=? order by id
                """,team,utc(start),cutoff,cutoff).stream().map(i->new PatrolPolicy.Due(i.id(),instant(i.originalDueAt()),
                    asOf(i.firstDeliveredAt(),cutoff),i.status().equals("ACCEPTED")?asOf(i.closedAt(),cutoff):null,
                    i.status().equals("CANCELED")?asOf(i.closedAt(),cutoff):null)).toList();
            // 昨日及更早的遗留项单独列示，不能污染当日应交分母。
            var carry=db.list(Item.class,"""
                select * from pm_collab_item where team_id=? and original_due_at<? and created_at<=?
                and kind in ('SCHEDULED_INSPECTION','SPECIAL_INSPECTION') and (closed_at is null or closed_at>?)
                and (first_delivered_at is null or first_delivered_at>=?) order by original_due_at,id
                """,team,utc(start),cutoff,cutoff,utc(start)).stream().map(i->new PatrolPolicy.Due(i.id(),
                    instant(i.originalDueAt()),asOf(i.firstDeliveredAt(),cutoff),null,null)).toList();
            var ids=java.util.stream.Stream.concat(facts.stream(),carry.stream()).map(PatrolPolicy.Due::id).distinct().toList();
            var context=new TreeMap<String,Object>();
            if(!ids.isEmpty()) {
                var args=new HashMap<String,Object>();
                args.put("ids",ids);
                args.put("cutoff",cutoff);
                String access=who==null?"true":acl.visibleSql(who,"VIEW",args).replace(":action","'VIEW'")+
                        " and "+acl.visibleSql(who,"DIGEST",args);
                var rows=db.named.queryForList("""
                    select i.id,i.assignee_agent_id,i.reviewer_agent_id,i.taken_by,i.updated_at,
                        a.snapshot,a.gaps_json from pm_collab_item i
                    left join pm_collab_artifact a on a.id=(select f.id from pm_collab_artifact f
                        where f.item_id=i.id and f.state='READY' and f.delivered_at<=:cutoff
                        order by f.delivered_at desc,f.version_no desc limit 1)
                    where i.id in (:ids) and
                    """+access,args);
                if(rows.size()!=ids.size()) throw denied();
                for(var row:rows) {
                    var failed=new TreeSet<String>();
                    var evidence=row.get("snapshot");
                    int findings=0;
                    if(evidence!=null) {
                        var node=cmd.json.readTree(evidence.toString());
                        for(var check:node.path("checks").properties())
                            if("FAIL".equals(check.getValue().asText())) failed.add(check.getKey());
                        findings=node.path("findingCount").asInt(0);
                    }
                    var owner=row.get("taken_by");
                    if(owner==null) owner=evidence==null?row.get("assignee_agent_id"):row.get("reviewer_agent_id");
                    context.put(row.get("id").toString(),fields("owner",owner,"failed",failed,"findings",findings,
                            "gaps",row.get("gaps_json")==null?List.of():cmd.strings(row.get("gaps_json").toString())));
                }
            }
            var snapshot = cmd.encode(fields("today",facts,"carry",carry,"context",context));
            var digest = hash(snapshot);
            var existing = db.value("select id from pm_collab_digest where team_id=? and cutoff_at=? and content_hash=?",team,cutoff,digest);
            if (existing!=null) return new Result(existing,db.count("select version from pm_collab_digest where id=?",existing),"READY",trace);
            long revision = 1+db.count("select count(*) from pm_collab_digest where team_id=? and cutoff_at=?",team,cutoff);
            var id = id();
            db.db.update("""
                insert into pm_collab_digest(id,team_id,cutoff_at,version,content_hash,snapshot,reason,created_by,created_at)
                values(?,?,?,?,?,?,?,?,?)
                """,id,team,cutoff,revision,digest,snapshot,text(reason,1000),who==null?"scheduler":who.user(),cmd.now());
            return new Result(id,revision,"READY",trace);
    }

    private record Boundary(String teamId,LocalDateTime cutoffAt) {}

    /** 每个原始截止和当日迟交分别落版。以团队行串行化定时任务与人工更正。 */
    public void reconcileDigests() {
        if (!cmd.switches.enabled()) return;
        var now=cmd.now();
        var rows=db.list(Boundary.class,"""
                select b.* from (
                  select team_id,original_due_at cutoff_at from pm_collab_item
                    where original_due_at<=? and kind in ('SCHEDULED_INSPECTION','SPECIAL_INSPECTION')
                  union select team_id,first_delivered_at from pm_collab_item
                    where first_delivered_at>original_due_at and first_delivered_at<=?
                    and kind in ('SCHEDULED_INSPECTION','SPECIAL_INSPECTION')
                ) b join pm_collab_team t on b.team_id=t.id and t.enabled=true and t.valid_until>?
                where not exists(select 1 from pm_collab_digest d where d.team_id=b.team_id and d.cutoff_at=b.cutoff_at)
                order by b.cutoff_at,b.team_id limit 100
                """,now,now,now);
        for (var row:rows) cmd.transaction(()->{
            acl.active(row.teamId(),true);
            return snapshot(null,row.teamId(),row.cutoffAt(),"截止与迟交自动汇总",id());
        });
    }

    private Instant asOf(LocalDateTime at, LocalDateTime cutoff) {
        return at==null || at.isAfter(cutoff)?null:instant(at);
    }

    private record Digest(String id,String teamId,LocalDateTime cutoffAt,LocalDateTime createdAt,long version,String snapshot,
                          String teamName,String priorId,LocalDateTime priorCutoff,Long priorVersion,String priorSnapshot) {}

    private List<PatrolPolicy.Due> today(tools.jackson.databind.JsonNode root) {
        return Arrays.asList(cmd.json.treeToValue(root.isArray()?root:root.path("today"),PatrolPolicy.Due[].class));
    }

    public List<Map<String,Object>> digests(Subject who,String key) {
        return digestPage(who,key,1,100).items();
    }

    private static final String SNAPSHOT_ITEMS="""
            json_table(if(json_type(d.snapshot)='ARRAY',d.snapshot,
                json_merge_preserve(json_extract(d.snapshot,'$.today'),json_extract(d.snapshot,'$.carry'))),
                '$[*]' columns(item_id varchar(36) path '$.id')) f
            join pm_collab_item i on i.id=f.item_id and i.team_id=d.team_id
            """;

    public Page<Map<String,Object>> digestPage(Subject who,String key,int page,int size) {
        var args=new HashMap<String,Object>();
        var visibleSql=acl.visibleSql(who,"VIEW",args);
        args.put("offset",offset(page,size));
        args.put("size",size);
        // 分页前按团队找到前一份有权查看的快照。只读本页及这些前版，跨页不拼接。
        String source=" from pm_collab_digest d join (select distinct d.id from pm_collab_digest d join "+
                SNAPSHOT_ITEMS+" where "+visibleSql+") permitted on permitted.id=d.id";
        String filter=key==null?"":" where d.id=:key";
        if(key!=null) args.put("key",key);
        long total=db.named.queryForObject("select count(*)"+source+filter,args,Long.class);
        var rows=db.named.query("""
                with ordered as (
                    select d.id,lag(d.id) over(partition by d.team_id order by d.cutoff_at,d.version,d.id) prior_id
                """+source+"""
                )
                select d.id,d.team_id,d.cutoff_at,d.created_at,d.version,d.snapshot,t.name team_name,
                    p.id prior_id,p.cutoff_at prior_cutoff,p.version prior_version,p.snapshot prior_snapshot
                from ordered o join pm_collab_digest d on d.id=o.id join pm_collab_team t on t.id=d.team_id
                left join pm_collab_digest p on p.id=o.prior_id
                """+filter+" order by d.created_at desc,d.id desc limit :size offset :offset",args,db.mapper(Digest.class));
        var result=new ArrayList<Map<String,Object>>();
        if(rows.isEmpty()) return new Page<>(result,total,page,size);
        var allowed=new HashMap<String,Item>();
        var ids=new HashSet<String>();
        for(var row:rows) {
            ids.add(row.id());
            if(row.priorId()!=null) ids.add(row.priorId());
        }
        args.put("digestIds",ids);
        String items="select distinct i.* from pm_collab_digest d join "+SNAPSHOT_ITEMS+
                " where d.id in (:digestIds) and "+visibleSql;
        for(var item:db.named.query(items,args,db.mapper(Item.class))) allowed.put(item.id(),item);
        for(var row:rows) {
            var root=cmd.json.readTree(row.snapshot());
            var today=today(root);
            var previous=root.isArray()?List.<PatrolPolicy.Due>of():Arrays.asList(cmd.json.treeToValue(root.path("carry"),PatrolPolicy.Due[].class));
            var lines=new ArrayList<Map<String,Object>>();
            var facts=today.stream().filter(f->allowed.containsKey(f.id())).toList();
            var carry=previous.stream().filter(f->allowed.containsKey(f.id())).toList();
            var carried=new HashSet<>(carry);
            for(var due:java.util.stream.Stream.concat(facts.stream(),carry.stream()).toList()) {
                var item=allowed.get(due.id());
                var ctx=root.path("context").path(item.id());
                lines.add(fields("riskOwner",ctx.path("owner").asText("未记录"),"failedChecks",ctx.get("failed"),
                        "findingCount",ctx.get("findings"),"gaps",ctx.get("gaps"),"id",item.id(),"scope",item.scope(),"objective",item.objective(),
                        "carry",carried.contains(due),"delivery",due.delivery(),"deadline",due.deadline(),"accepted",due.accepted()));
            }
            Map<String,Object> prior=null;
            if(row.priorId()!=null) {
                var past=today(cmd.json.readTree(row.priorSnapshot())).stream().filter(f->allowed.containsKey(f.id())).toList();
                prior=fields("cutoffAt",row.priorCutoff(),"version",row.priorVersion(),
                        "summary",PatrolPolicy.summarize(past,instant(row.priorCutoff())));
            }
            if (!facts.isEmpty() || !carry.isEmpty()) result.add(fields("teamName",row.teamName(),"prior",prior,"lines",lines,"carry",carry,"id",row.id(),"teamId",row.teamId(),"version",row.version(),
                    "generatedAt",row.createdAt(),"cutoffAt",row.cutoffAt(),"summary",PatrolPolicy.summarize(facts,instant(row.cutoffAt())),"items",facts));
        }
        return new Page<>(result,total,page,size);
    }
}
