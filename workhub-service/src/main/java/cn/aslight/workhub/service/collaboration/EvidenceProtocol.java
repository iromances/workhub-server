package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.A2a;
import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;

/**
 * A2A 1.0 HTTP+JSON。隔离连接只允许精确的回环地址，入口不注册在门户认证链。
 * REQ-79894896：对外入口开关打开后，主机在白名单内的对端地址可以登记和核验，卡片可以声明多个技能；
 * 开关关闭时保持隔离试点的全部限制。员工委派另借用这里的出站 HTTP、目的地准入与连接限流（见文末）。
 */
public final class EvidenceProtocol {
    public static final String MIME="application/a2a+json";
    public static final int LIMIT=1048576;
    /** 隔离试点的合成技能；回执始终按 {inputRef, missing} 校验。 */
    static final String EVIDENCE_SKILL="check-evidence";
    private static final Set<String> TERMINAL=Set.of("COMPLETED","REJECTED","FAILED","CANCELED");
    private static final Pattern TASK_ID=Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final String peer;
    private final String base;
    private final String identity;
    private final String team;
    private HttpClient client;
    /** 对外入口开关已打开：接受白名单内的主机，卡片至少声明一个技能。 */
    private final boolean open;
    final String tenant;

    public EvidenceProtocol(CollaborationCommands cmd,String peer,String team,String identity,URI endpoint) {
        this(cmd,peer,team,identity,endpoint,"",null,null);
    }

    EvidenceProtocol(CollaborationCommands cmd,String peer,String team,String identity,URI endpoint,
                     String tenant,javax.net.ssl.SSLContext tls) {
        this(cmd,peer,team,identity,endpoint,tenant,tls,null);
    }

    /** properties 为空等同于对外入口开关关闭，只接受回环地址。 */
    EvidenceProtocol(CollaborationCommands cmd,String peer,String team,String identity,URI endpoint,
                     String tenant,javax.net.ssl.SSLContext tls,A2aProperties properties) {
        require(tenant!=null && tenant.matches("[A-Za-z0-9_-]{0,64}"),"租户标识无效");
        open=properties!=null && properties.nonLoopbackPeers(cmd.switches);
        String rejected=problem(endpoint,tenant,tls,open,properties);
        require(rejected==null,rejected);
        // 不跟随重定向，不使用代理：出站目的地只能是登记过的地址。
        var builder=HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER);
        if(tls!=null) builder.sslContext(tls);
        client=builder.build();
        this.tenant=tenant;
        this.cmd=cmd;
        this.db=cmd.store;
        this.peer=peer;
        this.team=team;
        this.identity=text(identity,100);
        this.base=endpoint.toString();
    }

    public record Input(String skill,String inputRef,List<String> checkKeys,List<String> observedKeys) {
        public Input {
            require("check-evidence".equals(skill) && inputRef!=null && inputRef.matches("demo-[0-9]{1,12}"),"技能或合成引用无效");
            checkKeys=checks(checkKeys);
            observedKeys=List.copyOf(observedKeys);
            require(checkKeys.stream().allMatch(k->k.matches("[A-Z_]{1,32}")) && checkKeys.containsAll(observedKeys)
                    && new HashSet<>(observedKeys).size()==observedKeys.size(),"检查项无效");
        }
    }

    public record Task(String taskId,String contextId,String itemId,String state,String snapshot) {}

    /**
     * 出站目的地的准入，返回空表示可用，否则返回原因。
     * 对外入口开关关闭时只接受精确的回环地址（隔离试点，不回退）；打开后不能带用户信息、路径、查询串或片段，主机须在白名单内。
     * 两种情况下都不跟随重定向、不使用代理；http 地址不能夹带租户标识或专用证书。
     */
    static String problem(URI endpoint,String tenant,javax.net.ssl.SSLContext tls,boolean open,A2aProperties properties) {
        String scheme=endpoint.getScheme();
        if (!open) return Set.of("http","https").contains(scheme) && "127.0.0.1".equals(endpoint.getHost())
                && endpoint.getPort()>1024 && endpoint.toString().equals(scheme+"://127.0.0.1:"+endpoint.getPort())
                && ("https".equals(scheme) || tenant.isEmpty() && tls==null)?null:"仅支持受信回环连接";
        if (!Set.of("http","https").contains(scheme)) return "对端地址须以 http:// 或 https:// 开头";
        if (!"https".equals(scheme) && !(tenant.isEmpty() && tls==null)) return "http 对端不能带租户标识或专用证书";
        String host=endpoint.getHost();
        if (host==null || host.isBlank() || endpoint.getRawUserInfo()!=null || endpoint.getPort()==0
                || !endpoint.getRawPath().isEmpty() || endpoint.getRawQuery()!=null || endpoint.getRawFragment()!=null)
            return "对端地址须是不带路径的主机地址";
        // IPv6 字面量在 URI 里带方括号，白名单里按不带方括号的写法登记。
        String allowed=host.startsWith("[") && host.endsWith("]")?host.substring(1,host.length()-1):host;
        return properties.allowsHost(allowed)?null:"对端地址不在白名单内";
    }

    /** 出站客户端；测试用它核对重定向与代理策略，或替换成替身。 */
    HttpClient client() { return client; }
    void client(HttpClient replacement) { client=replacement; }

    private void enabled() { enabled("OUT"); }

    private void enabled(String direction) {
        cmd.switches.requireEnabled();
        if (!cmd.switches.a2a() || db.count("""
            select count(*) from pm_collab_peer p join pm_collab_team t on t.id=p.team_id
            where p.id=? and p.team_id=? and p.endpoint=? and p.principal=? and p.tenant_code=? and p.enabled=true
            and t.enabled=true and t.valid_until>? and p.card_hash is not null and p.flow_mode in ('BOTH',?)
            """,peer,team,base,identity,tenant,cmd.now(),direction)!=1) throw denied();
    }

    Object inboundRequest(PeerTraffic.Request<Object> action) throws IOException,InterruptedException {
        enabled("IN");
        return new PeerTraffic(cmd,peer).inbound(action);
    }

    /** skills 是卡片里登记的技能清单（标识与是否带 tags）的紧凑 JSON；卡片没有可用技能时为空。 */
    record Inspection(boolean protocol,boolean address,boolean tenant,boolean skill,boolean identity,String version,String digest,
                      String skills) {
        boolean valid() {return protocol && address && tenant && skill && identity;}
    }

    Inspection observe(String token) throws IOException,InterruptedException {
        if (!cmd.switches.enabled() || !cmd.switches.a2a()) throw denied();
        var card=http("/.well-known/agent-card.json",null,token);
        var api=card.path("supportedInterfaces");
        String version=card.path("version").asText("");
        // REQ-79894896：入口开关关闭时仍要求恰好一个 check-evidence；打开后至少声明一个技能即可，多个技能逐项记录。
        String skills=skills(card);
        boolean accepted=open?skills!=null
                :card.path("skills").size()==1 && EVIDENCE_SKILL.equals(card.path("skills").path(0).path("id").asText());
        return new Inspection(api.size()==1 && "HTTP+JSON".equals(api.path(0).path("protocolBinding").asText()) &&
                "1.0".equals(api.path(0).path("protocolVersion").asText()),
                base.equals(api.path(0).path("url").asText()),
                !card.has("tenant") && tenant.equals(api.path(0).path("tenant").asText("")),
                accepted,
                "bearer".equalsIgnoreCase(card.path("securitySchemes").path("auth").path("httpAuthSecurityScheme").path("scheme").asText()),
                version.matches("[0-9]{1,6}([.][0-9]{1,6}){0,3}")?version:"未标明",hash(cmd.encode(card)),skills);
    }

    /** 卡片的技能清单：每项记标识与是否带 tags。没有技能、标识不是非空文本或标识重复时为空。 */
    private String skills(JsonNode card) {
        var skills=new ArrayList<Map<String,Object>>();
        var ids=new HashSet<String>();
        for(var skill:card.path("skills")) {
            String id=skill.path("id").asText("");
            if (!skill.isObject() || !skill.path("id").isTextual() || id.isBlank() || id.length()>128 || !ids.add(id)) return null;
            skills.add(fields("id",id,"tags",skill.has("tags")));
        }
        return skills.isEmpty()?null:A2aSupport.compact(cmd.json,skills);
    }

    /** 已登记的技能标识；没有记录时为空列表。 */
    static List<String> skillIds(String skillsJson,ObjectMapper json) {
        if (skillsJson==null || skillsJson.isBlank()) return List.of();
        var ids=new ArrayList<String>();
        for(var skill:json.readTree(skillsJson)) ids.add(skill.path("id").asText(""));
        return List.copyOf(ids);
    }

    public String inspect(String token) throws IOException,InterruptedException {
        var card=observe(token);
        require(card.valid(),"卡片地址、版本、技能或认证不符");
        return card.digest();
    }

    String verify(String token) throws IOException,InterruptedException {
        var card=observe(token);
        require(card.valid(),"卡片地址、版本、技能或认证不符");
        db.db.update("""
            update pm_collab_peer set card_hash=?,skills_json=?,version=version+1 where id=? and team_id=? and endpoint=? and principal=? and tenant_code=? and enabled=false and review_required=false and card_hash is null
            """,card.digest(),card.skills(),peer,team,base,identity,tenant);
        return card.digest();
    }

    public void subscribe(String task,String subscription,int port,String secret,String token) throws IOException,InterruptedException {
        enabled();
        require(port>1024 && port<=65535 && task.matches("[a-zA-Z0-9_-]{1,128}") && subscription.matches("[a-f0-9-]{36}"),"订阅参数无效");
        var card=http("/.well-known/agent-card.json",null,token);
        if(!card.path("capabilities").path("pushNotifications").asBoolean(false)
                || !hash(cmd.encode(card)).equals(db.value("select card_hash from pm_collab_peer where id=?",peer))) throw denied();
        var answer=http("/tasks/"+task+"/pushNotificationConfigs",fields("id",subscription,"taskId",task,
                "url","http://127.0.0.1:"+port+"/callbacks/"+subscription,
                "authentication",Map.of("schemes",List.of("Bearer"),"credentials",secret)),token);
        require(subscription.equals(answer.path("id").asText()) && task.equals(answer.path("taskId").asText()),"订阅未确认");
    }

    private JsonNode http(String path,Object body,String token) throws IOException,InterruptedException {
        var builder=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(15))
                .header("A2A-Version","1.0").header("Accept",MIME).header("Authorization","Bearer "+text(token,512));
        if (!tenant.isEmpty()) builder.header("A2A-Tenant",tenant);
        if (body!=null) {
            byte[] input=cmd.encode(body).getBytes(StandardCharsets.UTF_8);
            if(input.length>LIMIT) throw new Rejected(413,"请求过大");
            builder.header("Content-Type",MIME).POST(HttpRequest.BodyPublishers.ofByteArray(input));
        }
        return new PeerTraffic(cmd,peer).call(path.startsWith("/.well-known/"),()->{
            if(body!=null) enabled();
            var response=client.send(builder.build(),HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(),LIMIT));
            if(response.statusCode()!=200) throw new IOException("协议响应未确认");
            return cmd.json.readTree(response.body());
        });
    }

    private Task task(String direction,String principal,String taskId) {
        var task=db.one(Task.class,"""
            select * from pm_collab_remote_task where peer_id=? and direction=? and principal=? and task_id=?
            """,peer,direction,principal,taskId);
        if(task==null) throw hidden();
        return task;
    }

    private void save(String direction,String principal,Task task) {
        db.db.update("""
            insert into pm_collab_remote_task(id,peer_id,direction,principal,task_id,context_id,item_id,state,snapshot,updated_at)
            values(?,?,?,?,?,?,?,?,?,?) on duplicate key update state=values(state),snapshot=values(snapshot),updated_at=values(updated_at)
            """,id(),peer,direction,principal,task.taskId,task.contextId,task.itemId,task.state,task.snapshot,cmd.now());
    }

    /** 调用方须在事务外发送。发送意图先落库，未知结果不得换键重试。 */
    public Task send(String item,Input input,String prior,String token) throws IOException,InterruptedException {
        enabled();
        var msg=fields("messageId",id(),"role","ROLE_USER","parts",List.of(Map.of("data",input)));
        var key=(String)msg.get("messageId");
        cmd.transaction(()->{
            var i=db.item(item,true);
            if(i==null || !team.equals(i.teamId()) || i.closed()) throw denied();
            if(db.count("""
                select count(*) from pm_collab_remote_message where item_id=? and direction='OUT' and state in ('UNKNOWN','SENDING')
                """,item)>0) throw conflict("待核对，禁止重发");
            var last=db.value("""
                select task_id from pm_collab_remote_task where item_id=? and direction='OUT' and peer_id=?
                and principal=? order by updated_at desc,id desc limit 1
                """,item,peer,identity);
            if (!Objects.equals(last,prior)) throw conflict("必须关联最近任务");
            if (prior!=null) {
                var previous=task("OUT",identity,prior);
                msg.put("contextId",previous.contextId);
                if ("INPUT_REQUIRED".equals(previous.state)) msg.put("taskId",prior);
                else if (TERMINAL.contains(previous.state)) msg.put("referenceTaskIds",List.of(prior));
                else throw conflict("执行尚未终止");
            }
            db.db.update("""
                insert into pm_collab_remote_message(id,peer_id,direction,principal,message_id,item_id,content_hash,state,created_at)
                values(?,?,'OUT',?,?,?,?,'SENDING',?)
                """,id(),peer,identity,key,item,hash(cmd.encode(msg)),cmd.now());
            return null;
        });
        try {
            enabled();
            var response=http("/message:send",Map.of("message",msg,"configuration",Map.of("returnImmediately",true)),token);
            return receive(item,response.path("task"),key,(String)msg.get("taskId"),(String)msg.get("contextId"),input);
        } catch (IOException|InterruptedException|RuntimeException e) {
            db.db.update("update pm_collab_remote_message set state='UNKNOWN' where peer_id=? and message_id=? and state='SENDING'",peer,key);
            throw e;
        }
    }

    /** 未知发送仅用人工提供的候选任务号查历史。完整出站消息及唯一键必须同时匹配。 */
    public Task recover(String item,String candidate,String token) throws IOException,InterruptedException {
        enabled();
        require(candidate.matches("[A-Za-z0-9_-]{1,128}"),"无效任务编号");
        // 已收妥对端回执但本地关联尚未提交时，仅允许原事项未绑定的任务回查。
        if(db.count("""
            select count(*) from pm_collab_remote_message m
            where m.peer_id=? and m.direction='OUT' and m.principal=? and m.item_id=? and m.task_id=?
            and not exists(select 1 from pm_collab_remote_link l where l.peer_id=m.peer_id and l.task_id=m.task_id)
            and exists(select 1 from pm_collab_remote_link l join pm_collab_item i on l.attempt_id=i.attempt_id
                where l.peer_id=m.peer_id and l.item_id=m.item_id and i.id=m.item_id and l.task_id is null)
            """,peer,identity,item,candidate)>0) {
            var known=task("OUT",identity,candidate);
            if(!known.itemId.equals(item)) throw hidden();
            return poll(candidate,token,false);
        }
        var result=http("/tasks/"+candidate+"?historyLength=100",null,token);
        if (!candidate.equals(result.path("id").asText())) throw hidden();
        for(var message:result.path("history")) {
            String key=message.path("messageId").asText("");
            if (key.isBlank()) continue;
            var confirmed=cmd.transaction(()->{
                var row=db.item(item,true);
                if (row==null || row.closed() || !row.teamId().equals(team)) throw denied();
                if (db.count("""
                    select count(*) from pm_collab_remote_message where peer_id=? and principal=? and item_id=?
                    and direction='OUT' and state in ('UNKNOWN','SENDING') and message_id=? and content_hash=? for update
                    """,peer,identity,item,key,hash(cmd.encode(message)))!=1) return null;
                var input=cmd.json.treeToValue(message.path("parts").path(0).path("data"),Input.class);
                var task=receive(item,result,key,message.path("taskId").asText(null),message.path("contextId").asText(null),input);
                cmd.audit(id(),team,item,"peer/"+peer,"RECOVER",key,row.version(),task.state);
                return task;
            });
            if(confirmed!=null) return confirmed;
        }
        throw hidden();
    }

    /** 回调只作为核对提示，不采用回调内的终态或成果。 */
    public Task hint(String taskId,String eventId,String token) throws IOException,InterruptedException {
        enabled();
        var old=task("OUT",identity,taskId);
        String key=hash(cmd.encode(List.of(peer,identity,taskId,text(eventId,128))));
        if (db.count("select count(*) from pm_collab_receipt where consumer='a2a' and event_id=?",key.substring(0,36))>0)
            return old;
        var latest=poll(taskId,token,false);
        db.db.update("insert into pm_collab_receipt values('a2a',?,?) on duplicate key update event_id=event_id",
                key.substring(0,36),cmd.now());
        return latest;
    }

    public Task poll(String taskId,String token,boolean cancel) throws IOException,InterruptedException {
        enabled();
        var old=task("OUT",identity,taskId);
        if(cancel && TERMINAL.contains(old.state)) return old;
        var response=http("/tasks/"+taskId+(cancel?":cancel":""),cancel?Map.of():null,token);
        try {
            return receive(old.itemId,response,null,taskId,old.contextId,null);
        } catch(Rejected ex) {
            if(ex.status==409) cmd.transaction(()->{
                enabled();
                var item=db.item(old.itemId,true);
                if(item==null || !team.equals(item.teamId())) throw denied();
                var fingerprint=hash(cmd.encode(List.of(peer,identity,taskId,response))).substring(0,36);
                if(db.db.update("insert ignore into pm_collab_receipt values('dispute',?,?)",fingerprint,cmd.now())==1) {
                    var trace=id();
                    cmd.audit(trace,team,item.id(),"peer/"+peer,"TERMINAL_CONFLICT",fingerprint,item.version(),"MANUAL");
                    cmd.publish("REMOTE_CONFLICT",item,"scheduler",trace,Map.of("peerId",peer),fingerprint);
                }
                return null;
            });
            throw ex;
        }
    }

    private Task receive(String item,JsonNode result,String key,String expected,String context,Input input) {
        return cmd.transaction(()->{
            enabled();
            db.item(item,true);
            String taskId=result.path("id").asText("");
            String ctx=result.path("contextId").asText("");
            String state=result.path("status").path("state").asText("");
            require(taskId.matches("[A-Za-z0-9_-]{1,128}") && ctx.matches("[A-Za-z0-9_-]{1,128}")
                    && (expected==null || expected.equals(taskId)) && (context==null || context.equals(ctx))
                    && state.matches("TASK_STATE_(SUBMITTED|WORKING|INPUT_REQUIRED|AUTH_REQUIRED|COMPLETED|CANCELED|REJECTED|FAILED)"),"任务回执无效");
            state=state.substring(11);
            if(expected!=null) {
                var old=task("OUT",identity,expected);
                if(TERMINAL.contains(old.state)) {
                    if(!old.itemId.equals(item) || !old.state.equals(state)
                            || "COMPLETED".equals(state) && !cmd.json.readTree(old.snapshot).equals(
                                    result.path("artifacts").path(0).path("parts").path(0).path("data")))
                        throw conflict("终态冲突，需人工核对");
                    return old;
                }
            } else if (db.count("select count(*) from pm_collab_remote_task where peer_id=? and direction='OUT' and principal=? and task_id=?",
                    peer,identity,taskId)>0) throw conflict("对端复用任务标识");
            String snapshot="{}";
            // 协作事项只使用 check-evidence，成果始终按原结构校验；文本与其他结构化技能的分支见 artifact，由员工委派的回查使用。
            if ("COMPLETED".equals(state))
                snapshot=evidence(cmd.json,result.path("artifacts").path(0).path("parts").path(0),input==null?null:input.inputRef());
            var task=new Task(taskId,ctx,item,state,snapshot);
            save("OUT",identity,task);
            if(key!=null) changed(db.db.update("""
                    update pm_collab_remote_message set state=?,task_id=? where peer_id=? and message_id=? and direction='OUT'
                    and item_id=? and principal=? and state in ('SENDING','UNKNOWN')
                    """,state,taskId,peer,key,item,identity));
            return task;
        });
    }

    // ---- REQ-79894896 员工委派：只借出站 HTTP、目的地准入与连接限流，不写协作事项的远端消息与任务表 ----

    /** 发送一条消息（完整的 A2A Message 对象）并立即返回对端的 Task。调用方须先落库发送意图，且不在事务内。 */
    public JsonNode dispatch(Object message,String token) throws IOException,InterruptedException {
        enabled();
        return taskOf(http("/message:send",fields("message",message,"configuration",Map.of("returnImmediately",true)),token));
    }

    /** 读取对端任务；history 为真时带最近 100 条消息，供未知发送的找回比对。 */
    public JsonNode task(String taskId,String token,boolean history) throws IOException,InterruptedException {
        enabled();
        require(taskId!=null && TASK_ID.matcher(taskId).matches(),"无效任务编号");
        return taskOf(http("/tasks/"+taskId+(history?"?historyLength=100":""),null,token));
    }

    /** 请求对端取消任务，返回对端的 Task。 */
    public JsonNode cancel(String taskId,String token) throws IOException,InterruptedException {
        enabled();
        require(taskId!=null && TASK_ID.matcher(taskId).matches(),"无效任务编号");
        return taskOf(http("/tasks/"+taskId+":cancel",Map.of(),token));
    }

    /** 回包里的 Task：对接规范里发送消息的回包是 {"task": …}；直接返回 Task 的对端（A2A 规范的写法）同样接受。 */
    private static JsonNode taskOf(JsonNode response) {
        return response!=null && response.isObject() && response.has("id") && response.has("status")?response:response.path("task");
    }

    /** Task 回执通过公共校验后的字段：任务号、上下文号与去掉前缀的状态。expected 非空时须与回执一致。 */
    record Receipt(String taskId,String contextId,String state) {}

    static Receipt receipt(JsonNode result,String expectedTask,String expectedContext) {
        String taskId=result.path("id").asText(""),ctx=result.path("contextId").asText(""),state=result.path("status").path("state").asText("");
        require(result.isObject() && TASK_ID.matcher(taskId).matches() && TASK_ID.matcher(ctx).matches()
                && state.matches("TASK_STATE_(SUBMITTED|WORKING|INPUT_REQUIRED|AUTH_REQUIRED|COMPLETED|CANCELED|REJECTED|FAILED)")
                && (expectedTask==null || expectedTask.equals(taskId)) && (expectedContext==null || expectedContext.equals(ctx)),"任务回执无效");
        return new Receipt(taskId,ctx,state.substring(11));
    }

    /**
     * REQ-79894896 成果按技能与模式校验，返回可直接保存的结果：check-evidence 保持 {inputRef, missing} 的紧凑 JSON（隔离试点的原结构），
     * 文本任务是第一个成果的第一个 Part 的文本，其他结构化技能是它的 data（序列化后不超过 256 KiB）。inputRef 非空时须与成果引用一致。
     */
    static String artifact(ObjectMapper json,String mode,String skill,JsonNode result,String inputRef) {
        var parts=result.path("artifacts").path(0).path("parts");
        require(parts.isArray() && parts.size()>=1,"成果结构无效");
        var part=parts.path(0);
        if (EVIDENCE_SKILL.equals(skill)) return evidence(json,part,inputRef);
        if (A2a.TEXT.equals(mode)) {
            require(part.isObject() && part.size()==1 && part.path("text").isTextual() && !part.path("text").asText().isBlank(),
                    "文本任务的成果须是文本 Part");
            return part.path("text").asText();
        }
        var data=part.path("data");
        require(part.isObject() && part.size()==1 && part.has("data") && !data.isMissingNode() && !data.isNull(),
                "结构化任务的成果须是数据 Part");
        String compact=A2aSupport.compact(json,data);
        require(compact.getBytes(StandardCharsets.UTF_8).length<=A2aSupport.RESULT_MAX,"成果超过 256 KiB");
        return compact;
    }

    /** 隔离试点 check-evidence 的成果：Part 恰好是 {inputRef, missing}，检查项为空或大写下划线。 */
    private static String evidence(ObjectMapper json,JsonNode part,String inputRef) {
        var data=part.path("data");
        require(part.size()==1 && data.size()==2 && data.path("missing").isArray()
                && data.path("inputRef").asText("").matches("demo-[0-9]{1,12}"),"成果结构无效");
        if(inputRef!=null) require(inputRef.equals(data.path("inputRef").asText()),"成果引用不符");
        for(var missing:data.path("missing")) require(missing.asText("").matches("[A-Z_]{1,32}"),"非法检查项");
        return A2aSupport.compact(json,data);
    }

    private Map<String,Object> response(Task task) {
        var result=fields("id",task.taskId,"contextId",task.contextId,"status",Map.of("state","TASK_STATE_"+task.state));
        if (task.state.equals("COMPLETED")) result.put("artifacts",List.of(Map.of("artifactId",task.taskId,
                "parts",List.of(Map.of("data",cmd.json.readTree(task.snapshot))))));
        return result;
    }

    private record Intake(CollaborationAccess access,Subject operator,String template) {}
    private final Map<String,Intake> intakes=new java.util.concurrent.ConcurrentHashMap<>();

    /** 由受信宿主绑定本地经办人及范围模板。不得从协议请求读取委派身份。 */
    public void bindIntake(String principal,String template,Subject operator,CollaborationAccess access) {
        if(operator.delegated()) throw denied();
        access.item(operator,template,"REMOTE");
        intakes.put(principal,new Intake(access,operator,template));
    }

    private void mirror(String principal,Item parent,Task task,Input input) {
        var route=intakes.get(principal);
        if(route==null) return;
        if(!route.template.equals(parent.id())) throw denied();
        var who=route.operator;
        route.access.item(who,parent.id(),"REMOTE");
        String key=db.value("select item_id from pm_collab_inbound where peer_id=? and principal=? and task_id=?",
                peer,principal,task.taskId);
        if(key==null) {
            if(input==null || !cmd.strings(parent.checksJson()).containsAll(input.checkKeys)) throw denied();
            route.access.authorize(who,team,parent.scope(),"ASSIGN");
            var request=new NewItem(id(),null,team,"REMOTE_CHECK",parent.scope(),
                    new Window(instant(parent.windowFrom()),instant(parent.windowTo())),parent.assigneeAgentId(),parent.reviewerAgentId(),
                    "入站材料核对",input.checkKeys,"NORMAL",instant(cmd.now().plusHours(1)));
            key=new PatrolItems(cmd,route.access).insert(who,request,null,parent.id(),id()).id();
            db.db.update("insert into pm_collab_inbound values(?,?,?,?)",peer,principal,task.taskId,key);
        }
        var i=db.item(key,true);
        if(i.closed()) throw conflict("入站事项已结束");
        var a=db.attempt(i.attemptId(),true);
        if(a.terminal()) throw conflict("已处理");
        String artifact=null;
        var now=cmd.now();
        boolean done="COMPLETED".equals(task.state),cancel="CANCELED".equals(task.state);
        if(done) {
            var missing=cmd.strings(cmd.json.readTree(task.snapshot).path("missing").toString());
            var checks=new TreeMap<String,String>();
            for(String k:cmd.strings(i.checksJson())) checks.put(k,missing.contains(k)?"NOT_VERIFIED":"PRESENT");
            String snapshot=cmd.encode(fields("taskId",task.taskId,"checks",checks,"findingCount",0));
            artifact=id();
            db.db.update("""
                    insert into pm_collab_artifact(id,item_id,attempt_id,version_no,purpose,author_agent_id,source_ref,
                        content_hash,snapshot,gaps_json,state,created_at,delivered_at)
                    values(?,?,?,1,'REMOTE',?,?,?,?,?,'READY',?,?)
                    """,artifact,key,a.id(),a.agentId(),task.taskId,hash(snapshot),snapshot,cmd.encode(missing),now,now);
        }
        changed(db.db.update("update pm_collab_attempt set status=?,artifact_id=?,finished_at=?,updated_at=? where id=?",
                done?"SUCCEEDED":task.state,artifact,done||cancel?now:null,now,a.id()));
        changed(db.db.update("""
                update pm_collab_item set status=?,review_state=?,version=version+1,active_artifact_id=?,
                first_delivered_at=?,closed_at=?,updated_at=? where id=?
                """,cancel?"CANCELED":"ACTIVE",done?"PENDING":"NONE",artifact,done?now:null,cancel?now:null,now,key));
        var current=db.item(key,false);
        cmd.audit(id(),team,key,"peer/"+principal,"INBOUND",task.taskId,current.version(),task.state);
        cmd.publish(done?"ARTIFACT_READY":"ATTEMPT_CHANGED",current,"peer/"+principal,id(),
                done?Map.of("taskId",task.taskId,"attemptId",a.id(),"artifactId",artifact)
                        :Map.of("taskId",task.taskId,"attemptId",a.id()),id());
    }

    /** 身份与本地事项均由连接入口绑定，不接收报文内指定的员工或资源。 */
    public Object inbound(String principal,String item,String method,String path,byte[] body) {
        enabled("IN");
        if(body.length>LIMIT) throw new Rejected(413,"请求过大");
        return cmd.transaction(()->{
            var i=db.item(item,true);
            if(i==null || !team.equals(i.teamId()) || i.closed()) throw denied();
            if(method.equals("POST") && path.equals("/message:send")) {
                var root=cmd.json.readTree(body);
                var msg=root.path("message");
                var parts=msg.path("parts");
                require("ROLE_USER".equals(msg.path("role").asText()) && parts.size()==1 && parts.path(0).size()==1
                        && parts.path(0).has("data") && !msg.has("taskId") && !msg.has("contextId"),"只接收单一结构化材料");
                var input=cmd.json.treeToValue(parts.path(0).path("data"),Input.class);
                String key=text(msg.path("messageId").asText(""),100);
                var digest=hash(cmd.encode(root));
                var old=db.value("""
                    select task_id from pm_collab_remote_message where peer_id=? and direction='IN' and principal=? and message_id=?
                    """,peer,principal,key);
                if (old!=null) {
                    if(!task("IN",principal,old).itemId.equals(item)) throw hidden();
                    if(db.count("select count(*) from pm_collab_remote_message where peer_id=? and direction='IN' and principal=? and message_id=? and content_hash=?",
                            peer,principal,key,digest)!=1) throw conflict("同键异文");
                    return Map.of("task",response(task("IN",principal,old)));
                }
                var missing=input.checkKeys.stream().filter(k->!input.observedKeys.contains(k)).toList();
                boolean immediate=root.path("configuration").path("returnImmediately").asBoolean(false);
                var task=new Task(id(),id(),item,immediate?"SUBMITTED":"COMPLETED",
                        cmd.encode(Map.of("inputRef",input.inputRef,"missing",missing)));
                mirror(principal,i,task,input);
                save("IN",principal,task);
                db.db.update("""
                    insert into pm_collab_remote_message(id,peer_id,direction,principal,message_id,item_id,content_hash,task_id,state,created_at)
                    values(?,?,'IN',?,?,?,?,?,?,?)
                    """,id(),peer,principal,key,item,digest,task.taskId,task.state,cmd.now());
                return Map.of("task",response(task));
            }
            if (method.equals("GET") && path.matches("/tasks(\\?pageSize=1(&pageToken=[a-f0-9-]{36})?)?")) {
                String cursor=path.contains("pageToken=")?path.split("pageToken=")[1]:null;
                var list=db.list(Task.class,"""
                    select * from pm_collab_remote_task where peer_id=? and direction='IN' and principal=? and item_id=?
                    order by updated_at desc,id desc
                    """,peer,principal,item);
                int start=0;
                if(cursor!=null) {
                    while(start<list.size() && !cursor.equals(list.get(start).taskId)) start++;
                    require(start<list.size(),"游标无效");
                    start++;
                }
                int end=Math.min(list.size(),start+(path.contains("?")?1:20));
                return fields("tasks",list.subList(start,end).stream().map(this::response).toList(),"totalSize",list.size(),
                        "pageSize",path.contains("?")?1:20,"nextPageToken",end<list.size()?list.get(end-1).taskId:"");
            }
            if (!path.matches("/tasks/[a-f0-9-]{36}(:cancel)?")) throw new Rejected(501,"未启用的能力");
            var found=task("IN",principal,path.substring(7,43));
            if(!found.itemId.equals(item)) throw hidden();
            boolean cancel=path.endsWith(":cancel");
            require(method.equals(cancel?"POST":"GET"),"方法无效");
            if (cancel && TERMINAL.contains(found.state)) throw conflict("终态不可取消");
            if (!TERMINAL.contains(found.state)) {
                found=new Task(found.taskId,found.contextId,item,cancel?"CANCELED":"COMPLETED",found.snapshot);
                mirror(principal,i,found,null);
                save("IN",principal,found);
            }
            return response(found);
        });
    }
}
