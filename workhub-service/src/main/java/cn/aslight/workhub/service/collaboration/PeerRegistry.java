package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

@Service
public class PeerRegistry {
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;
    /** REQ-79894896：出站目的地白名单与对外入口开关；未装配时等同于开关关闭，只接受回环地址与宿主注入的连接。 */
    private A2aProperties properties=new A2aProperties("","",20,20,1800,"",false,false);
    /** REQ-79894896：配置里的对端令牌，按连接表的引用名解析；未装配时没有可用令牌。 */
    private A2aPeerCredentials credentials=A2aPeerCredentials.none();

    public PeerRegistry(CollaborationCommands cmd, CollaborationAccess acl) {
        this.cmd = cmd;
        this.db = cmd.store;
        this.acl = acl;
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setA2aProperties(A2aProperties properties) { if (properties!=null) this.properties=properties; }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setCredentials(A2aPeerCredentials credentials) { if (credentials!=null) this.credentials=credentials; }

    /** 由隔离宿主注入的受信连接。门户不能任意配置 URL 或传入令牌。 */
    public interface Binding {
        String alias();
        String teamId();
        String principal();
        java.net.URI endpoint();
        String token();
        default String direction(){return "BOTH";}
        default String tenant(){return "";}
        default javax.net.ssl.SSLContext tls(){return null;}
        default int callbackPort(){return 0;}
        Instant validUntil();
    }

    /**
     * 对端的启用与“允许数字员工委派”。delegationEnabled 为空表示保持原值：不带该字段的旧请求只改启用状态。
     */
    public record Change(String requestKey,Long expectedVersion,String teamId,String alias,boolean enabled,Boolean delegationEnabled) implements Command {
        public Change(String requestKey,Long expectedVersion,String teamId,String alias,boolean enabled) {
            this(requestKey,expectedVersion,teamId,alias,enabled,null);
        }
    }
    /**
     * 连接表的一行。skillsJson 是核验时记下的卡片技能清单，delegationEnabled 是是否允许数字员工向该对端委派（REQ-79894896）。
     * flowMode、pendingMode 与 updated_at 在 MySQL 里是不可见列，读取时须显式列出。
     */
    record Peer(String id,String teamId,String principal,String endpoint,String credentialRef,
                String cardHash,boolean enabled,long version,String tenantCode,int failures,
                String pendingCard,String pendingEndpoint,String verifiedBy,boolean reviewRequired,String flowMode,String pendingMode,
                String skillsJson,boolean delegationEnabled) {}

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    List<Binding> bindings=List.of();

    private EvidenceProtocol adapter(String id,Binding b) {
        return new EvidenceProtocol(cmd,id,b.teamId(),b.principal(),b.endpoint(),b.tenant(),b.tls(),properties);
    }

    /** 对外入口开关已打开：非回环的对端地址与配置提供的受信绑定由此可用。 */
    private boolean open() { return properties.nonLoopbackPeers(cmd.switches); }

    private static String direction(String code) {
        return switch (code) {
            case "IN" -> "仅接收";
            case "OUT" -> "仅发起";
            case "BOTH" -> "双向";
            default -> throw denied();
        };
    }

    private Binding trusted(String team,String ref) {
        if (!cmd.switches.a2a()) throw unavailable("连接未启用");
        var match=bindings.stream().filter(b->b.alias().equals(ref) && team.equals(b.teamId()) &&
                b.validUntil().isAfter(instant(cmd.now()))).findFirst().orElse(null);
        // REQ-79894896：宿主没有注入时，入口开关打开后可由已登记的连接加配置里的令牌解析。
        if (match==null) match=registered(team,ref);
        if (match==null) throw denied();
        direction(match.direction());
        return match;
    }

    /** 同一团队下引用名对应的已登记连接；引用名不唯一时无法确定是哪一个，按不可用处理。 */
    private Binding registered(String team,String ref) {
        if (!open() || team==null || ref==null) return null;
        var rows=db.list(Peer.class,"select *,flow_mode,pending_mode from pm_collab_peer where team_id=? and credential_ref=?",team,ref);
        return rows.size()==1?configured(rows.getFirst()):null;
    }

    /**
     * 已登记的连接作为受信绑定：端点、身份、租户与方向取自连接表，令牌按引用名取自配置，有效期随团队。
     * 团队不存在或已到期、令牌没有配置时返回空，该连接因此不可用，不回落为空令牌。
     */
    private Binding configured(Peer p) {
        var team=p.teamId==null?null:db.team(p.teamId,false);
        var token=credentials.token(p.credentialRef).orElse(null);
        if (team==null || !team.validUntil().isAfter(cmd.now()) || token==null) return null;
        return new Binding() {
            public String alias() {return p.credentialRef;}
            public String teamId() {return p.teamId;}
            public String principal() {return p.principal;}
            public java.net.URI endpoint() {return java.net.URI.create(p.endpoint);}
            public String token() {return token;}
            public String tenant() {return p.tenantCode;}
            public String direction() {return p.flowMode;}
            public Instant validUntil() {return instant(team.validUntil());}
        };
    }

    /** 连接对应的受信绑定：先取宿主注入的，其次取已登记连接加配置令牌（仅入口开关打开时）。 */
    private Binding binding(Peer p) {
        var injected=bindings.stream().filter(x->p.teamId.equals(x.teamId()) && p.credentialRef.equals(x.alias())).findFirst().orElse(null);
        return injected!=null?injected:open()?configured(p):null;
    }

    private record Check(String peerId,long peerVersion,LocalDateTime checkedAt,boolean protocolOk,boolean addressOk,
                         boolean tenantOk,boolean skillOk,boolean identityOk,String cardVersion,boolean accepted) {}

    private static Map<String,Object> field(String label,String before,String after) {
        return fields("label",label,"before",before,"after",after,"changed",!before.equals(after));
    }

    private List<Map<String,Object>> differences(Peer p,List<Check> history) {
        var last=history.isEmpty()?null:history.getFirst();
        var b=binding(p);
        var prior=history.stream().filter(c->c.accepted && c.peerVersion<p.version &&
                (p.pendingCard==null || c.peerVersion<p.version-1)).findFirst().orElse(null);
        String previous=prior==null?"未记录":prior.cardVersion;
        String address=b==null?"待核验":!p.endpoint.equals(b.endpoint().toString())?"新受信地址":"原受信地址";
        return List.of(
                field("卡片版本",previous,last==null?"未记录":last.cardVersion),
                field("协议","A2A 1.0",last!=null && !last.protocolOk?"版本或绑定不符":"A2A 1.0"),
                field("受信地址","原受信地址",last!=null && !last.addressOk?"与受信地址不符":address),
                field("租户","原租户",b==null?"待核验":!p.tenantCode.equals(b.tenant()) || last!=null && !last.tenantOk?"租户不符":"原租户"),
                field("方向",direction(p.flowMode),b==null?"待核验":direction(b.direction())),
                field("技能","材料完整性核对",last!=null && !last.skillOk?"技能范围不符":"材料完整性核对"),
                field("身份","原受信身份",b==null?"待核验":!p.principal.equals(b.principal()) || last!=null && !last.identityOk?"身份或认证不符":"原受信身份"));
    }

    public List<Map<String,Object>> list(Subject who) {
        return list(who,PortalWindow.all());
    }

    public List<Map<String,Object>> list(Subject who,PortalWindow window) {
        acl.admin(who);
        if (!cmd.switches.a2a()) throw unavailable("连接未启用");
        var peers=window.rows(db,"select *,flow_mode,pending_mode from pm_collab_peer order by updated_at desc,id desc",Map.of(),db.mapper(Peer.class));
        if(peers.isEmpty()) return List.of();
        var history=new HashMap<String,List<Check>>();
        for(var check:db.named.query("select * from pm_collab_peer_inspection where peer_id in (:ids) order by id desc",
                Map.of("ids",peers.stream().map(Peer::id).toList()),db.mapper(Check.class)))
            history.computeIfAbsent(check.peerId,k->new ArrayList<>()).add(check);
        return peers.stream()
                .map(p->fields("id",p.id,"teamId",p.teamId,"alias",p.credentialRef,"enabled",p.enabled,
                        "delegationEnabled",p.delegationEnabled,"skills",EvidenceProtocol.skillIds(p.skillsJson,cmd.json),
                        "differences",differences(p,history.getOrDefault(p.id,List.of())),
                        "inspections",history.getOrDefault(p.id,List.of()),"failures",p.failures,"pendingCard",p.pendingCard,
                        "reviewRequired",p.reviewRequired,"canRestore",!p.reviewRequired || p.pendingCard!=null && !who.user().equals(p.verifiedBy),
                        "endpointChanged",p.pendingEndpoint!=null && !p.endpoint.equals(p.pendingEndpoint),
                        "cardHash",p.cardHash,"protocolVersion","1.0","version",p.version)).toList();
    }

    public Result save(Subject who,String key,Change in) {
        return cmd.run(who,"SAVE_PEER",key==null?"new":key,in,()->{
            acl.admin(who);
            if(!cmd.switches.a2a()) throw denied();
            if (in.enabled || key==null) acl.active(in.teamId,true);
            return new CollaborationCommands.Target(in.teamId,null);
        },trace->{
            if(key==null) {
                require(!in.enabled && in.expectedVersion==null,"新建连接默认暂停");
                String id=id();
                var b=trusted(in.teamId,in.alias);
                adapter(id,b);
                db.db.update("""
                    insert into pm_collab_peer(id,team_id,endpoint,principal,credential_ref,version,created_at,tenant_code,flow_mode,delegation_enabled)
                    values(?,?,?,?,?,1,?,?,?,?)
                    """,id,in.teamId,b.endpoint().toString(),b.principal(),in.alias,cmd.now(),b.tenant(),b.direction(),
                        Boolean.TRUE.equals(in.delegationEnabled));
                return new Result(id,1,"DISABLED",trace);
            }
            var row=db.one(Peer.class,"select *,flow_mode,pending_mode from pm_collab_peer where id=? for update",key);
            if (row==null || !row.teamId.equals(in.teamId) || !row.credentialRef.equals(in.alias)) throw hidden();
            version(in.expectedVersion,row.version);
            if(in.enabled) {
                var b=trusted(in.teamId,in.alias);
                if(db.count("""
                        select count(*) from pm_collab_peer_inspection where peer_id=? and accepted=false and
                        id=(select max(id) from pm_collab_peer_inspection where peer_id=?)
                        """,key,key)>0) throw conflict("最近核验未通过，请重新核验");
                if(!row.tenantCode.equals(b.tenant()) || !row.principal.equals(b.principal())) throw denied();
                if(row.reviewRequired) {
                    if(row.pendingCard==null || !b.direction().equals(row.pendingMode) || who.user().equals(row.verifiedBy) ||
                            !b.endpoint().toString().equals(row.pendingEndpoint)) throw denied();
                    if((!row.endpoint.equals(row.pendingEndpoint) || !row.flowMode.equals(row.pendingMode)) && (db.count("""
                            select count(*) from pm_collab_remote_task where peer_id=? and state not in ('CANCELED','COMPLETED','FAILED','REJECTED')
                            """,key)>0 || db.count("select count(*) from pm_collab_remote_message where peer_id=? and state in ('UNKNOWN','SENDING')",key)>0))
                        throw conflict("旧连接有未决回执");
                    changed(db.db.update("""
                        update pm_collab_peer set card_hash=pending_card,endpoint=pending_endpoint,pending_card=null,
                        pending_endpoint=null,flow_mode=pending_mode,pending_mode=null,review_required=false,failures=0,enabled=true,version=version+1 where id=? and version=?
                        """,key,row.version));
                    cmd.audit(trace,row.teamId,null,who.ref(),"PEER_REVIEW",key,row.version+1,"APPROVED");
                    return new Result(key,row.version+1,"ENABLED",trace);
                }
                if(row.cardHash==null || !row.flowMode.equals(b.direction()) || !row.endpoint.equals(b.endpoint().toString())) throw denied();
            }
            // REQ-79894896：“允许数字员工委派”随连接设置一起保存；请求不带该字段时保持原值。
            changed(in.delegationEnabled==null
                    ?db.db.update("update pm_collab_peer set enabled=?,version=version+1 where id=? and version=?",in.enabled,key,row.version)
                    :db.db.update("update pm_collab_peer set enabled=?,delegation_enabled=?,version=version+1 where id=? and version=?",
                        in.enabled,in.delegationEnabled,key,row.version));
            return new Result(key,row.version+1,in.enabled?"ENABLED":"DISABLED",trace);
        });
    }

    public Result verify(Subject who,String key,Change in) {
        acl.admin(who);
        var row=db.one(Peer.class,"select *,flow_mode,pending_mode from pm_collab_peer where id=?",key);
        if(row==null || !row.teamId.equals(in.teamId) || !row.credentialRef.equals(in.alias)) throw hidden();
        version(in.expectedVersion,row.version);
        if(row.enabled) throw conflict("请先暂停连接");
        var b=trusted(in.teamId,in.alias);
        if(!row.tenantCode.equals(b.tenant()) || !row.principal.equals(b.principal())) throw denied();
        var adapter=adapter(key,b);
        try {
            var observation=adapter.observe(b.token());
            db.db.update("""
                insert into pm_collab_peer_inspection(peer_id,peer_version,checked_at,protocol_ok,address_ok,tenant_ok,
                    skill_ok,identity_ok,card_version,accepted) values(?,?,?,?,?,?,?,?,?,?)
                """,key,row.version,cmd.now(),observation.protocol(),observation.address(),observation.tenant(),
                observation.skill(),observation.identity(),observation.version(),observation.valid());
            require(observation.valid(),"卡片与受信范围不符，请核对逐字段差异");
            String card=observation.digest();
            return cmd.run(who,"VERIFY_PEER",key,in,()->{
                acl.admin(who);
                acl.active(row.teamId,true);
                return new CollaborationCommands.Target(row.teamId,null);
            },trace->{
                if(row.reviewRequired || !row.flowMode.equals(b.direction()) || !row.endpoint.equals(b.endpoint().toString()) || row.cardHash!=null && !card.equals(row.cardHash)) {
                    // 技能清单随卡片一起登记；复核通过时卡片摘要换成待复核的那一份，技能清单已是它的。
                    changed(db.db.update("""
                        update pm_collab_peer set pending_card=?,pending_endpoint=?,pending_mode=?,verified_by=?,review_required=true,skills_json=?,version=version+1
                        where id=? and enabled=false and version=?
                        """,card,b.endpoint().toString(),b.direction(),who.user(),observation.skills(),key,row.version));
                    return new Result(key,row.version+1,"REVIEW_REQUIRED",trace);
                }
                changed(db.db.update("""
                    update pm_collab_peer set card_hash=?,skills_json=?,version=version+1 where id=? and enabled=false and version=?
                    """,card,observation.skills(),key,row.version));
                return new Result(key,row.version+1,"VERIFIED",trace);
            });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("核验被中断");
        } catch (java.io.IOException e) { throw unavailable("连接不可用"); }
    }

    public record Remote(String requestKey,Long expectedVersion,String peerId,String taskId,
                         EvidenceProtocol.Input input,String approvalId) implements Command {}

    /** 出站目的地：协议适配器与其受信绑定。 */
    record Destination(EvidenceProtocol protocol,Binding binding) {}

    private Destination resolve(String team,String peer) {
        var row=db.one(Peer.class,"select *,flow_mode,pending_mode from pm_collab_peer where id=?",peer);
        if(row==null || !row.enabled || !row.teamId.equals(team)) throw hidden();
        var b=trusted(team,row.credentialRef);
        if(!row.tenantCode.equals(b.tenant()) || !row.endpoint.equals(b.endpoint().toString()) || !row.principal.equals(b.principal())) throw denied();
        if(!row.flowMode.equals(b.direction()) || "IN".equals(row.flowMode)) throw denied();
        return new Destination(adapter(row.id,b),b);
    }

    // ---- REQ-79894896：员工委派读取连接，不经过上面的人员操作路径 ----

    /** 对端别名即连接表里的凭据引用名。同一别名可能登记在多个团队下，由调用方判断是否唯一。 */
    List<Peer> peers(String alias) {
        return alias==null?List.of():db.list(Peer.class,"select *,flow_mode,pending_mode from pm_collab_peer where credential_ref=?",alias);
    }

    Peer peer(String id) {
        return id==null?null:db.one(Peer.class,"select *,flow_mode,pending_mode from pm_collab_peer where id=?",id);
    }

    /**
     * 连接当前能否作为员工委派的出站目的地。返回空表示可用，否则返回原因，由委派服务按顺序给出提示。
     * 这里不改任何状态：团队停用或到期、尚未核验、受信绑定或令牌缺失、地址不在白名单、与受信范围不符。
     */
    String outboundProblem(Peer p) {
        var team=p.teamId==null?null:db.team(p.teamId,false);
        if (team==null || !team.enabled() || !team.validUntil().isAfter(cmd.now())) return "所属团队未启用或已到期";
        if (p.cardHash==null) return "对端尚未核验";
        if (!Set.of("IN","OUT","BOTH").contains(p.flowMode)) return "连接方向无效";
        var b=binding(p);
        if (b==null) return open() && !credentials.token(p.credentialRef).isPresent()?"未配置引用 "+p.credentialRef+" 的令牌":"受信连接未配置";
        if (!b.validUntil().isAfter(instant(cmd.now()))) return "受信连接已到期";
        var problem=EvidenceProtocol.problem(b.endpoint(),b.tenant(),b.tls(),open(),properties);
        if (problem!=null) return problem;
        if (!p.tenantCode.equals(b.tenant()) || !p.endpoint.equals(b.endpoint().toString()) || !p.principal.equals(b.principal())
                || !p.flowMode.equals(b.direction())) return "与受信范围不符";
        return null;
    }

    /** 员工委派用的出站目的地。调用方须先用 {@link #outboundProblem} 确认可用；不可用时返回空。 */
    Destination destination(Peer p) {
        if (p==null || outboundProblem(p)!=null) return null;
        var b=binding(p);
        return new Destination(adapter(p.id,b),b);
    }

    /** 意图先提交，HTTP 在事务外执行。失联保留 UNKNOWN，仅按已知任务号查询。 */
    public Result remote(Subject who,String key,String op,Remote in) {
        if(who.delegated() || !cmd.switches.a2a()) throw denied();
        if (!Set.of("remote-attempts","input","recover","reconcile","cancel").contains(op)) throw denied();
        boolean first="remote-attempts".equals(op);
        var current=first?db.item(key,false):null;
        var attempt=db.attempt(first && current!=null?current.attemptId():key,false);
        if(attempt==null || first && current==null) throw hidden();
        String item=attempt.itemId();
        boolean recovering="recover".equals(op);
        boolean sending=first || "input".equals(op);
        var i=acl.visible(who,item,false);
        if(!acl.allowed(who,i.teamId(),i.scope(),"REMOTE")) throw denied();
        if (sending && !cmd.switches.governance()) new Governance(cmd,acl).requirePilot(i.teamId());
        var dest=resolve(i.teamId(),in.peerId);
        var adapter=dest.protocol();
        var token=dest.binding().token();
        try {
            if(sending) {
                require(in.input!=null && in.input.checkKeys().equals(cmd.strings(i.checksJson())),"检查范围须与事项相符");
                String card=adapter.inspect(token);
                if(!card.equals(db.value("select card_hash from pm_collab_peer where id=?",in.peerId))) throw denied();
            }
            var receipt=cmd.run(who,"REMOTE_"+op.toUpperCase(Locale.ROOT),key,in,()->acl.item(who,item,"REMOTE"),trace->{
                var row=db.item(item,true);
                var a=db.attempt(attempt.id(),true);
                version(in.expectedVersion,row.version());
                boolean manual=!first && acl.takeoverOwner(who,row);
                if(!a.id().equals(row.attemptId()) || row.closed() || (!"ACTIVE".equals(row.status()) && !manual) || a.terminal()
                        || !"REMOTE_CHECK".equals(row.kind())) throw conflict("任务已失效");
                if(sending) {
                    var peer=db.one(Peer.class,"select *,flow_mode,pending_mode from pm_collab_peer where id=? for update",in.peerId);
                    if(peer==null || !peer.enabled || !peer.teamId.equals(i.teamId())) throw denied();
                    var pending=new Governance(cmd,acl).gate(who,row,"REMOTE",in.peerId,
                            Arrays.asList(op,a.id(),in.taskId,in.input,peer.cardHash,peer.version),2);
                    if (pending!=null) return pending;
                }
                if(first) {
                    if(!"QUEUED".equals(a.status()) || !acl.allowed(who,row.teamId(),row.scope(),"ASSIGN")) throw denied();
                    String prior=db.value("select task_id from pm_collab_remote_link where item_id=? order by sequence_no desc limit 1",item);
                    if(!Objects.equals(prior,in.taskId)) throw conflict("需要关联上次任务");
                    db.db.update("""
                        insert into pm_collab_remote_link(attempt_id,item_id,sequence_no,peer_id,input_ref,request_id)
                        values(?,?,?,?,?,?)
                        """,a.id(),item,a.sequenceNo(),in.peerId,in.input.inputRef(),trace);
                } else if(recovering) {
                    if (!"UNKNOWN".equals(a.status()) || in.taskId==null || db.count("""
                        select count(*) from pm_collab_remote_link where attempt_id=? and peer_id=? and task_id is null
                        """,a.id(),in.peerId)!=1) throw hidden();
                    changed(db.db.update("update pm_collab_remote_link set request_id=? where attempt_id=?",trace,a.id()));
                } else {
                    if(!"REMOTE".equals(a.purpose()) || in.taskId==null || db.count("""
                        select count(*) from pm_collab_remote_link where attempt_id=? and peer_id=? and task_id=?
                        """,a.id(),in.peerId,in.taskId)!=1) throw hidden();
                    if(sending && (!"INPUT_REQUIRED".equals(a.status()) || !in.input.inputRef().equals(
                            db.value("select input_ref from pm_collab_remote_link where attempt_id=?",a.id())))) throw denied();
                    changed(db.db.update("update pm_collab_remote_link set request_id=? where attempt_id=?",trace,a.id()));
                }
                changed(db.db.update("update pm_collab_attempt set purpose='REMOTE',status='UNKNOWN',updated_at=? where id=?",cmd.now(),a.id()));
                changed(db.db.update("update pm_collab_item set version=version+1,updated_at=? where id=?",cmd.now(),item));
                return new Result(a.id(),row.version()+1,"UNKNOWN",trace);
            });
            if ("PENDING".equals(receipt.status())) return receipt;
            // 只有首次请求可认领一次网络操作，重复请求读取本地状态。
            if(db.db.update("""
                update pm_collab_remote_link set request_id=null where attempt_id=? and request_id=?
                """,receipt.id(),receipt.traceId())==0) {
                var existing=db.attempt(receipt.id(),false);
                return new Result(existing.id(),db.item(item,false).version(),existing.status(),receipt.traceId());
            }
            var task=recovering?adapter.recover(item,in.taskId,token):sending?adapter.send(item,in.input,in.taskId,token):adapter.poll(in.taskId,token,"cancel".equals(op));
            var result=apply(who,receipt,task,false);
            if(!db.attempt(receipt.id(),false).terminal())
                PeerCallbacks.subscribe(cmd,in.peerId,who.user(),receipt.id(),task.taskId(),adapter,dest.binding());
            return result;
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("中断，须核对任务");
        } catch(java.io.IOException e) { throw unavailable("未获确认，禁止盲重发"); }
    }

    void refresh(Subject who,Item i,Attempt a,String peer,String task) throws java.io.IOException,InterruptedException {
        acl.item(who,i.id(),"REMOTE");
        if(!a.id().equals(i.attemptId()) || db.count("select count(*) from pm_collab_remote_link where attempt_id=? and peer_id=? and task_id=?",
                a.id(),peer,task)!=1) throw hidden();
        var dest=resolve(i.teamId(),peer);
        var reply=dest.protocol.poll(task,dest.binding.token(),false);
        if(!reply.state().equals(a.status())) apply(who,new Result(a.id(),i.version(),"POLL",id()),reply,true);
    }

    private Result apply(Subject who,Result receipt,EvidenceProtocol.Task task,boolean polling) {
        return cmd.transaction(()->{
            var i=acl.visible(who,task.itemId(),true);
            if (!acl.allowed(who,i.teamId(),i.scope(),"REMOTE")) throw denied();
            var a=db.attempt(receipt.id(),true);
            if(i.closed() || !i.id().equals(a.itemId()) || !a.id().equals(i.attemptId()) || !"REMOTE".equals(a.purpose())
                    || a.terminal() || i.version()!=receipt.version()) throw conflict("状态变化，需核对");
            // 收到回执只改变执行状态，人工裁决仍由当前接管人完成。
            boolean escalated="ESCALATED".equals(i.status());
            if (escalated && !polling && !acl.takeoverOwner(who,i)) throw denied();
            var now=cmd.now();
            String state=task.state();
            boolean done="COMPLETED".equals(state);
            boolean failed=Set.of("FAILED","REJECTED","CANCELED").contains(state);
            String artifact=null;
            if(done) {
                var data=cmd.json.readTree(task.snapshot());
                var gaps=cmd.strings(data.path("missing").toString());
                var keys=cmd.strings(i.checksJson());
                require(keys.containsAll(gaps) && data.path("inputRef").asText().equals(
                        db.value("select input_ref from pm_collab_remote_link where attempt_id=?",a.id())),"回执不属于本次请求");
                var checks=new TreeMap<String,String>();
                for(var k:keys) checks.put(k,gaps.contains(k)?"NOT_VERIFIED":"PRESENT");
                String snapshot=cmd.encode(fields("checks",checks,"findingCount",0,"taskId",task.taskId(),
                        "inputRef",data.path("inputRef").asText(),"contextId",task.contextId()));
                artifact=id();
                db.db.update("""
                    insert into pm_collab_artifact(id,item_id,attempt_id,version_no,previous_id,purpose,author_agent_id,
                    source_ref,content_hash,snapshot,gaps_json,state,created_at,delivered_at)
                    values(?,?,?,?,?,'REMOTE',?,?,?,?,?,'READY',?,?)
                    """,artifact,i.id(),a.id(),1+db.count("select count(*) from pm_collab_artifact where item_id=?",i.id()),
                        i.activeArtifactId(),a.agentId(),task.taskId(),hash(snapshot),snapshot,cmd.encode(gaps),now,now);
                state="SUCCEEDED";
            }
            changed(db.db.update("update pm_collab_remote_link set task_id=? where attempt_id=?",task.taskId(),a.id()));
            changed(db.db.update("update pm_collab_attempt set status=?,artifact_id=?,finished_at=?,updated_at=? where id=?",
                    state,artifact,done||failed?now:null,now,a.id()));
            // 直连、人工核对和轮询共用同一事务。收到终态时即停止订阅。
            if (done || failed)
                db.db.update("update pm_collab_watch set status='DONE' where attempt_id=?",a.id());
            changed(db.db.update("""
                update pm_collab_item set version=version+1,status=?,review_state=?,active_artifact_id=coalesce(?,active_artifact_id),
                first_delivered_at=coalesce(first_delivered_at,?),updated_at=? where id=?
                    """,failed || escalated?"ESCALATED":"ACTIVE",done?"PENDING":i.reviewState(),artifact,done?now:null,now,i.id()));
            cmd.publish(done?"ARTIFACT_READY":failed?"ESCALATED":"ATTEMPT_CHANGED",db.item(i.id(),false),
                    who.ref(),receipt.traceId(),done?Map.of("attemptId",a.id(),"artifactId",artifact,"status",state)
                            :Map.of("attemptId",a.id(),"status",state),receipt.traceId());
            return new Result(a.id(),i.version()+1,state,receipt.traceId());
        });
    }
}
