package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.service.agent.AgentAccessService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import tools.jackson.databind.ObjectMapper;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅显式选择本机专用合成库时运行，禁止以应用配置回退。 */
@EnabledIfEnvironmentVariable(named="WH319_MYSQL",matches="isolated")
class CollaborationMysqlTest {
    static final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:33319/wh319_stage?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC",
            "synthetic319",System.getenv("WH319_DB_PASSWORD"));
    final CollaborationStore db = new CollaborationStore(new JdbcTemplate(source));
    final Instant now = Instant.parse("2026-12-16T01:00:00Z");
    final ObjectMapper json = new ObjectMapper();
    final CollaborationCommands cmd = new CollaborationCommands(db,new CollaborationSwitches(true,true,true,true,true),
            json,new DataSourceTransactionManager(source),Clock.fixed(now,ZoneOffset.UTC));
    final AgentAccessService access = mock(AgentAccessService.class);
    final AgentMapper agents = mock(AgentMapper.class);
    final CollaborationAccess acl = new CollaborationAccess(access,agents,cmd);
    final CollaborationTeams teams = new CollaborationTeams(cmd,acl);
    final PatrolItems items = new PatrolItems(cmd,acl);
    final PatrolEvidence evidence = new PatrolEvidence(cmd,acl);
    final PatrolQueries queries = new PatrolQueries(cmd,acl);
    final Subject lead = Subject.human("陈晓晴-"+id().substring(0,8));
    final AgentScope scope = new AgentScope("A","TEST");
    final AgentScope other = new AgentScope("B","SIM");
    String team;

    @BeforeAll static void migrate(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        // 仅载入本需求的增量，不能在合成库中执行平台的历史初始化和数据脚本。
        var resolver=new org.springframework.core.io.support.PathMatchingResourcePatternResolver();
        var migrations=new ArrayList<>(List.of(resolver.getResources("classpath:db/schema/mysql/V20261216_*.sql")));
        migrations.add(resolver.getResource("classpath:db/schema/mysql/V20261218_144000__agent_collab_assist_guard.sql"));
        assertEquals(16,migrations.size());
        for (var script:migrations) {
            try (var stream=script.getInputStream()) {
                java.nio.file.Files.copy(stream,dir.resolve(Objects.requireNonNull(script.getFilename())));
            }
        }
        var flyway = Flyway.configure().dataSource(source).locations("filesystem:"+dir)
                .placeholderReplacement(false).cleanDisabled(true).load();
        flyway.migrate();
        assertEquals(0,flyway.migrate().migrationsExecuted);
    }

    @BeforeEach void prepare() {
        when(access.actor(anyString())).thenAnswer(x->new AgentAccessService.Actor(x.getArgument(0),
                Set.of("agent:view","agent:task:operate","agent:manage")));
        when(agents.findAgent(anyString())).thenAnswer(x->{
            String name=x.getArgument(0);
            var config=new AgentConfiguration(name,"demo",1L,"demo",List.of(scope,other),2,60,1);
            return new AgentDefinitionEntity(name,name,cmd.encode(config),true,name+"-owner",1,utc(now),utc(now),
                    "CRON","0 0 * * * *","Asia/Shanghai","SKIP",true,utc(now.plusSeconds(3600)),"demo",null,1,null);
        });
        team = makeTeam("INSPECTION");
    }

    String executorAlias="worker", reviewerAlias="reviewer";
    String makeTeam(String kind) {
        var grants = new ArrayList<Grant>();
        for (var pair:List.of(scope,other)) {
            grants.add(new Grant("USER",lead.user(),pair,List.of("VIEW","ASSIGN","MANAGE","REVIEW","DIGEST","ASSIST","GOVERN","TAKEOVER"),null));
            for (String approver:List.of("alpha","beta")) grants.add(new Grant("USER",approver,pair,approver.equals("beta")?List.of("VIEW","APPROVE","GOVERN"):List.of("VIEW","APPROVE"),null));
            grants.add(new Grant("AGENT",executorAlias,pair,List.of("WORK"),null));
            grants.add(new Grant("AGENT",reviewerAlias,pair,List.of("REVIEW"),null));
        }
        var input = new TeamInput(id(),null,id(),kind,reviewerAlias,lead.user(),now.plusSeconds(172800),true,false,null,grants);
        return teams.save(lead,null,input).id();
    }

    NewItem request() {
        return new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(now.minusSeconds(3600),now),
                executorAlias,reviewerAlias,"合成核对",List.of("A","B"),"NORMAL",now.plusSeconds(3600));
    }

    Artifact deliver(String key,boolean complete) {
        var item=db.item(key,false);
        String runId=id();
        db.db.update("insert into pm_collab_run_link values(?,?,?,?,?,?)",runId,item.attemptId(),key,id(),"INSPECTION",cmd.now());
        var run=mock(AgentRunEntity.class);
        when(run.id()).thenReturn(runId);
        when(run.agentId()).thenReturn(executorAlias);
        when(run.status()).thenReturn("COMPLETED");
        var report=Map.of("reportType","INSPECTION","scope",Map.of("businessLines",List.of("A"),
                "environments",List.of("TEST"),"window",Map.of("from",now.minusSeconds(3600).toString(),"to",now.toString())),
                "evidence",List.of("A","B").stream().map(k->Map.of("targetType","CHECK","targetKey",k,"source","synthetic","result","checked")).toList(),
                "checks",complete?List.of(Map.of("key","A","outcome","PASS"),Map.of("key","B","outcome","FAIL")):List.of());
        cmd.transaction(()->{evidence.capture(run,json.readTree(cmd.encode(report)));return null;});
        assertTrue(evidence.finish(run));
        assertTrue(evidence.finish(run));
        return db.artifact(db.item(key,false).activeArtifactId());
    }

    Action review(Artifact a,String decision) {
        return new Action(id(),db.item(a.itemId(),false).version(),"需核实",null,now.plusSeconds(7200),a.id(),
                a.versionNo(),decision,List.of("A"));
    }

    @Test void c01c03c04c08() throws Exception {
        assertFalse(acl.allowed(lead,team,new AgentScope("A","SIM"),"VIEW"));
        assertFalse(acl.allowed(lead,team,new AgentScope("B","TEST"),"VIEW"));
        assertTrue(acl.allowed(lead,team,other,"VIEW"));
        var request=request();
        var first=items.create(lead,request);
        assertEquals(first,items.create(lead,request));
        var key=first.id();
        assertEquals(1,queries.list(lead,team,null,1,20).total());
        assertEquals(0,queries.list(Subject.human("stranger"),team,null,1,20).total());
        var a=deliver(key,false);
        assertThrows(Rejected.class,()->items.act(lead,key,"reviews",review(a,"ACCEPT")));
        var back=review(a,"RETURN");
        assertEquals(items.act(lead,key,"reviews",back),items.act(lead,key,"reviews",back));
        var b=deliver(key,true);
        assertThrows(Rejected.class,()->items.act(lead,key,"reviews",review(a,"ACCEPT")));
        assertThrows(Rejected.class,()->cmd.transaction(()->{evidence.guard(null,db.value(
                "select conversation_id from pm_collab_run_link where run_id=?",a.sourceRef()));return null;}));
        db.db.update("""
            insert into pm_collab_grant_scope select team_id,revision,subject_type,'独立复查员',line_code,env_code,action_code,valid_until,revoked_at
            from pm_collab_grant_scope where team_id=? and subject_id=? and action_code in ('VIEW','REVIEW')
            """,team,lead.user());
        db.db.update("""
            insert into pm_collab_grant_scope select team_id,revision,subject_type,'worker-owner',line_code,env_code,action_code,valid_until,revoked_at
            from pm_collab_grant_scope where team_id=? and subject_id=? and action_code in ('VIEW','REVIEW')
            """,team,lead.user());
        assertThrows(Rejected.class,()->items.act(Subject.human("worker-owner"),key,"reviews",review(b,"ACCEPT")));
        assertEquals(1,db.count("select count(*) from pm_collab_review where item_id=?",key));
        var yes=review(b,"ACCEPT");
        var no=review(b,"RETURN");
        try (var pool=Executors.newFixedThreadPool(2)) {
            var futures=List.of(yes,no).stream().map(x->pool.submit(()->{
                try { items.act(x==yes?lead:Subject.human("独立复查员"),key,"reviews",x); return 1; }
                catch (Rejected ex) { assertEquals(409,ex.status);return 0; }
            })).toList();
            assertEquals(1,futures.getFirst().get()+futures.getLast().get());
        }
        assertEquals(2,queries.artifacts(lead,key).size());
        assertEquals(2,db.count("select count(*) from pm_collab_review where item_id=?",key));
        System.out.println("C04 item="+key+" V1="+a.contentHash()+" V2="+b.contentHash()+" concurrent decisions=1");
    }

    @Test void c02() throws Exception {
        var plans=new PatrolPlans(cmd,acl,items);
        String agentName="worker";
        var agent=agents.findAgent(agentName);
        db.db.update("update pm_collab_plan set enabled=false,active_agent=null where active_agent=?",agentName);
        var result=plans.save(lead,null,new PlanInput(id(),null,team,agentName,scope,List.of("A"),"Asia/Shanghai",60,true,now,1L));
        assertEquals(24,db.count("select count(*) from pm_collab_due where plan_id=?",result.id()));
        try(var pool=Executors.newFixedThreadPool(2)) {
            Callable<Boolean> claim=()->{
                try {return cmd.transaction(()->plans.claim(agent,false,agent.nextRunAt()));}
                catch (Rejected ex) {assertEquals(409,ex.status);return false;}
            };
            var both=pool.invokeAll(List.of(claim,claim));
            assertNotEquals(both.getFirst().get(),both.getLast().get());
        }
        assertEquals(1,db.count("select count(*) from pm_collab_item where team_id=? and attempt_id is not null",team));
        System.out.println("C02 plan="+result.id()+" windows=24 concurrent claims=1");
    }

    @Test void c06() {
        String key=items.create(lead,request()).id();
        for(int n=0;n<3;n++) items.act(lead,key,"reviews",review(deliver(key,false),"RETURN"));
        assertEquals("ESCALATED",db.item(key,false).status());
        assertEquals(3,db.count("select count(*) from pm_collab_attempt where item_id=?",key));
    }

    @Test void c05c07() {
        assertEquals(Set.of("TICKET","ALERT"),PatrolPolicy.effects(true,true,true,true,false,0,1));
        assertEquals(Set.of("TICKET"),PatrolPolicy.effects(true,true,true,true,false,2,1));
        assertEquals(Set.of("ALERT"),PatrolPolicy.effects(true,true,true,false,false,1,1));
        assertTrue(PatrolPolicy.effects(false,true,true,true,false,0,1).isEmpty());
        assertTrue(PatrolPolicy.effects(true,false,true,true,false,0,1).isEmpty());
        assertTrue(PatrolPolicy.effects(true,true,true,true,true,0,1).isEmpty());
        var sample=List.of(new PatrolPolicy.Due("1",now,now,now,null),new PatrolPolicy.Due("2",now,now,null,null),
                new PatrolPolicy.Due("3",now,now.plusSeconds(900),null,null));
        assertEquals(new PatrolPolicy.Summary(3,2,1,0,List.of("3")),PatrolPolicy.summarize(sample,now));
        assertEquals(new PatrolPolicy.Summary(3,3,1,1,List.of()),PatrolPolicy.summarize(sample,now.plusSeconds(900)));
    }

    String child(TeamHandoff handoff,String source,String target) {
        var req=new TeamHandoff.Request(id(),db.item(source,false).version(),target,"合成证据",now.plusSeconds(500));
        var ask=approvedHelp(handoff,source,req);
        var reply=new Action(id(),1L,"接手","worker",now.plusSeconds(3600),null,null,"ACCEPT",null);
        assertEquals(handoff.decide(lead,ask.id(),reply),handoff.decide(lead,ask.id(),reply));
        return db.value("select child_id from pm_collab_assist where id=?",ask.id());
    }

    @Test void c07CrossDay() {
        String key=items.create(lead,request()).id();
        db.db.update("update pm_collab_item set created_at=?,original_due_at=?,first_delivered_at=? where id=?",
                cmd.now().minusHours(12),cmd.now().minusHours(11),cmd.now().minusMinutes(1),key);
        var digest=queries.digest(lead,new DigestInput(id(),null,team,now,"跨日"));
        var row=queries.digests(lead,digest.id()).getFirst();
        assertEquals(1,((List<?>)row.get("carry")).size());
        assertEquals(0,((PatrolPolicy.Summary)row.get("summary")).due());
        db.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=? and action_code='VIEW'",cmd.now(),team);
        assertTrue(queries.digests(lead,digest.id()).isEmpty());
        System.out.println("C07 cross-day late=1 today=0 after revoke invisible");
    }

    @Test void c10Depth() {
        var h=new TeamHandoff(cmd,acl);
        h.items=items;
        var parent=items.create(lead,request()).id();
        var ask=approvedHelp(h,parent,new TeamHandoff.Request(id(),1L,makeTeam("DEVELOPMENT"),"请求",now.plusSeconds(900)));
        h.decide(lead,ask.id(),new Action(id(),1L,"暂不承接",null,null,null,null,"DECLINE",null));
        assertNull(db.value("select child_id from pm_collab_assist where id=?",ask.id()));
        String leaf=parent;
        for(int n=0;n<3;n++) leaf=child(h,leaf,makeTeam("DEVELOPMENT"));
        String last=leaf;
        String next=makeTeam("TEST");
        assertThrows(Rejected.class,()->child(h,last,next));
        db.db.update("update pm_collab_attempt set status='UNKNOWN' where item_id=?",last);
        assertThrows(Rejected.class,()->cmd.transaction(()->{items.queue(db.item(last,true),lead,"worker",cmd.now().plusHours(1),"转派",id());return null;}));
        var row=db.item(last,false);
        var old=row.attemptId();
        db.db.update("""
                insert into pm_collab_grant_scope select team_id,revision,subject_type,'接替员工',line_code,env_code,action_code,valid_until,revoked_at
                from pm_collab_grant_scope where team_id=? and subject_type='AGENT' and subject_id='worker'
                """,row.teamId());
        var gov=new Governance(cmd,acl);
        gov.publish(lead,new Governance.Rule(id(),0L,row.teamId(),scope,"ASSIGN",1,now.plusSeconds(3600)));
        var request=new Action(id(),row.version(),"回执已核对","接替员工",now.plusSeconds(1800),null,null,null,null);
        assertThrows(Rejected.class,()->items.act(lead,last,"assignments",request));
        assertEquals(0,db.count("select count(*) from pm_collab_approval where item_id=? and action_code='ASSIGN'",last));
        // 受控执行器返回取消终态，原轮次留存。
        db.db.update("update pm_collab_attempt set status='CANCELED',finished_at=? where id=?",cmd.now(),old);
        var approval=items.act(lead,last,"assignments",request);
        assertEquals("PENDING",approval.status());
        var digest=db.value("select frozen_hash from pm_collab_approval where id=?",approval.id());
        gov.decide(Subject.human("alpha"),approval.id(),new Governance.Decision(id(),1L,"APPROVE","准予改派",digest));
        items.act(lead,last,"assignments",new Action(id(),row.version(),"回执已核对","接替员工",now.plusSeconds(1800),null,null,null,null));
        assertEquals("CANCELED",db.attempt(old,false).status());
        assertEquals("接替员工",db.item(last,false).assigneeAgentId());
        assertEquals(2,db.count("select count(*) from pm_collab_attempt where item_id=?",last));
        assertEquals(2,((List<?>)queries.detail(lead,last).get("attempts")).size());
        System.out.println("C10 decline, depth 3 accepted, 4 rejected, UNKNOWN blocked, terminal then approved reassignment, both attempts retained");
    }

    @Test void c09c10c11abc() {
        var inbox=new CollaborationInbox(cmd,acl);
        var handoff=new TeamHandoff(cmd,acl);
        handoff.items=items;
        var p=items.create(lead,request()).id();
        var d=makeTeam("DEVELOPMENT");
        var q=makeTeam("TEST");
        assertTrue(((List<?>)queries.detail(lead,p).get("assistTargets")).contains(d));
        String dev=child(handoff,p,d);
        assertThrows(Rejected.class,()->child(handoff,dev,team));
        String qa=child(handoff,dev,q);
        String reviewHash=hash("review");
        var one=new TicketEvidence.Delivery("repo-a","demo","a".repeat(40),"mr1",true);
        var two=new TicketEvidence.Delivery("repo-b","demo","b".repeat(40),"mr2",true);
        var expected=Map.of("repo-a",one,"repo-b",two);
        String ticket=Long.toString(System.nanoTime());
        assertThrows(Rejected.class,()->TicketEvidence.baseline(ticket,expected,List.of(one),reviewHash));
        var wrong=new TicketEvidence.Delivery("repo-b","demo","b".repeat(40),"mr3",true);
        assertThrows(Rejected.class,()->TicketEvidence.baseline(ticket,expected,List.of(one,wrong),reviewHash));
        var baseline=TicketEvidence.baseline(ticket,expected,List.of(two,one),reviewHash);
        handoff.bind(dev,ticket,"TICKET_DEV",baseline,expected);
        var cases=List.of(new TicketEvidence.Case("case1","PASS",hash("proof")));
        var check=new TicketEvidence.Check(ticket,"TICKET_ACCEPT",baseline,"TEST",cases,List.of(),null);
        assertTrue(TicketEvidence.check(check,ticket,baseline,"TEST",Set.of("case1"),true,true,null));
        assertFalse(TicketEvidence.check(check,ticket,baseline,"SIM",Set.of("case1"),true,true,null));
        assertFalse(TicketEvidence.check(check,ticket,baseline,"TEST",Set.of("case2"),true,true,null));
        assertFalse(TicketEvidence.check(check,ticket,baseline,"TEST",Set.of("case1"),false,true,null));
        var post=new TicketEvidence.Check(ticket,"TICKET_VERIFY",baseline,"SIM",cases,List.of(),"R1");
        assertFalse(TicketEvidence.check(post,ticket,baseline,"SIM",Set.of("case1"),true,true,null));
        assertTrue(TicketEvidence.check(post,ticket,baseline,"SIM",Set.of("case1"),true,true,"R1"));
        handoff.bind(qa,ticket,"TICKET_ACCEPT",baseline,check);
        var newer=new TicketEvidence.Delivery("repo-b","demo","c".repeat(40),"mr2",true);
        var updated=Map.of("repo-a",one,"repo-b",newer);
        var next=TicketEvidence.baseline(ticket,updated,List.of(one,newer),reviewHash);
        handoff.bind(child(handoff,p,d),ticket,"TICKET_DEV",next,updated);
        assertEquals(2,db.count("select count(*) from pm_collab_handoff where ticket_id=? and expired_at is not null",ticket));
        System.out.println("C11c P="+p+" D="+dev+" Q="+qa+" A="+baseline+" B="+next+" expired=2");
        // 已接单的协助及审批回执应退出待办，留下一个真实待接管事项验证已读和重复投递。
        items.act(lead,p,"escalations",new Action(id(),db.item(p,false).version(),"待接管",null,null,null,null,null,null));
        for (int k=0;k<3;k++) {
            db.db.update("update pm_collab_outbox set delivered_at=null where item_id=?",p);
            for (int batch=0;batch<5;batch++) inbox.drain();
        }
        assertEquals(1,db.count("select count(*) from pm_collab_inbox where item_id=? and event_type='ITEM_ASSIGNED'",p));
        var waiting=inbox.list(lead,1,100,false,true).items().stream().filter(r->p.equals(r.get("itemId"))).toList();
        assertEquals(1,waiting.size());
        var notice=waiting.getFirst();
        assertEquals("ESCALATED",notice.get("eventType"));
        assertTrue(inbox.list(lead,1,100).items().stream().anyMatch(r->p.equals(r.get("itemId")) &&
                "APPROVED_INTENT".equals(r.get("eventType")) && Boolean.TRUE.equals(r.get("information")) &&
                r.get("handledAt")!=null && r.get("readAt")==null));
        String key=(String)notice.get("id");
        inbox.read(lead,key,new CollaborationInbox.Read(id(),(Long)notice.get("version")));
        assertEquals(1,db.count("select count(*) from pm_collab_inbox where id=? and read_at is not null and handled_at is null",key));
        assertThrows(Rejected.class,()->inbox.read(Subject.human("stranger"),key,new CollaborationInbox.Read(id(),2L)));
    }

    Process launch(Map<String,String> config) throws Exception {
        var process=new ProcessBuilder("python3","-I","src/test/peer319.py").redirectError(ProcessBuilder.Redirect.INHERIT).start();
        process.getOutputStream().write((cmd.encode(config)+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        process.getOutputStream().close();
        return process;
    }

    // 管道上的 readLine 不响应 JUnit 对测试线程的中断。独立等待一行，失败时由调用方 finally 关闭对端。
    static String peerLine(Process peer) throws Exception {
        var read = new FutureTask<>(peer.inputReader()::readLine);
        Thread.ofVirtual().name("a2a-test-peer-output").start(read);
        try {
            String line = read.get(5, TimeUnit.SECONDS);
            assertNotNull(line, "独立测试对端在返回下一行之前退出");
            return line;
        } catch (TimeoutException timeout) {
            throw new AssertionError("独立测试对端在 5 秒内未返回预期输出", timeout);
        } finally {
            read.cancel(true);
        }
    }

    @Test @org.junit.jupiter.api.Timeout(40)
    void c12c13c14c15() throws Exception {
        var http=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        String base="http://127.0.0.1:"+http.getAddress().getPort();
        var config=new HashMap<>(Map.of("base",base,"in",id(),"other",id(),"out",id(),"role","server"));
        config.put("state",java.nio.file.Files.createTempDirectory("peer319").resolve("tasks.json").toString());
        var process=launch(config);
        try {
            var endpoint=peerLine(process);
            String peer=id();
            String item=items.create(lead,request()).id();
            var protocol=new EvidenceProtocol(cmd,peer,team,"peer-test",java.net.URI.create(endpoint));
            var out=config.get("out");
            db.db.update("insert into pm_collab_peer(id,team_id,endpoint,principal,credential_ref,version,created_at) values(?,?,?,'peer-test','temporary',1,?)",
                    peer,team,endpoint,cmd.now());
            String digest=protocol.verify(out);
            System.out.println("C12 "+Instant.now()+" Java pid="+ProcessHandle.current().pid()+" peer pid="+process.pid()+
                    " HTTP+JSON 1.0 alias=peer-test card="+digest+" item="+item);
            var input=new EvidenceProtocol.Input("check-evidence","demo-7",List.of("A","B"),List.of());
            assertThrows(Rejected.class,()->protocol.send(item,input,null,out));
            assertThrows(Rejected.class,()->new EvidenceProtocol.Input("other","demo-7",List.of("A"),List.of()));
            db.db.update("update pm_collab_peer set enabled=true where id=?",peer);
            var first=protocol.send(item,input,null,out);
            assertEquals("INPUT_REQUIRED",first.state());
            var supplied=new EvidenceProtocol.Input("check-evidence","demo-7",List.of("A","B"),List.of("A"));
            var v1=protocol.send(item,supplied,first.taskId(),out);
            assertEquals(first.taskId(),v1.taskId());
            assertEquals("COMPLETED",v1.state());
            assertEquals("B",json.readTree(v1.snapshot()).path("missing").path(0).asText());
            var v2=protocol.send(item,new EvidenceProtocol.Input("check-evidence","demo-7",List.of("A","B"),List.of("A","B")),v1.taskId(),out);
            assertEquals(v1.contextId(),v2.contextId());
            assertNotEquals(v1.taskId(),v2.taskId());
            assertEquals(v2,protocol.poll(v2.taskId(),out,false));
            assertEquals(0,json.readTree(v2.snapshot()).path("missing").size());
            System.out.println("C13 V1="+v1+" V2="+v2);
            String cancel=items.create(lead,request()).id();
            var pending=protocol.send(cancel,input,null,out);
            try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var gate=new java.util.concurrent.CyclicBarrier(2);
                var read=pool.submit(()->{
                    gate.await();
                    try { return protocol.poll(pending.taskId(),out,false).state(); }
                    catch (Rejected ex) { if(ex.status!=409) throw ex; return "CONFLICT"; }
                });
                var stop=pool.submit(()->{gate.await();return protocol.poll(pending.taskId(),out,true).state();});
                assertEquals("CANCELED",stop.get());
                assertTrue(Set.of("CANCELED","INPUT_REQUIRED","CONFLICT").contains(read.get()));
                assertEquals("CANCELED",protocol.poll(pending.taskId(),out,false).state());
                System.out.println("C15 concurrent poll="+read.get()+" final=CANCELED");
            }
            String unknown=items.create(lead,request()).id();
            var lost=new EvidenceProtocol.Input("check-evidence","demo-99",List.of("A"),List.of());
            assertThrows(java.io.IOException.class,()->protocol.send(unknown,lost,null,out));
            assertThrows(Rejected.class,()->protocol.send(unknown,lost,null,out));
            assertEquals(1,db.count("select count(*) from pm_collab_remote_message where item_id=? and state='UNKNOWN'",unknown));
            for(int k=0;k<4;k++) System.out.println(peerLine(process));
            String received=peerLine(process);
            System.out.println(received);
            String candidate=received.split(" ")[4];
            assertThrows(Rejected.class,()->protocol.recover(unknown,v2.taskId(),out));
            var recovered=protocol.recover(unknown,candidate,out);
            assertEquals("INPUT_REQUIRED",recovered.state());
            assertEquals(0,db.count("select count(*) from pm_collab_remote_message where item_id=? and state='UNKNOWN'",unknown));
            assertEquals("CANCELED",protocol.poll(candidate,out,true).state());
            for (String event:List.of("new","old","old")) assertEquals("CANCELED",protocol.hint(candidate,event,out).state());
            assertEquals("CANCELED",protocol.poll(candidate,out,true).state());
            System.out.println("C15 original unknown recovered by history "+candidate+" canceled; late hints ignored");
            System.out.println("C15 unknown item="+unknown+" intents=1 retry=blocked, recovered="+protocol.poll(v2.taskId(),out,false).state());
            var registry=new PeerRegistry(cmd,acl);
            var callbacks=new PeerCallbacks(cmd,registry);
            http.createContext("/callbacks/",callbacks);
            http.start();
            registry.bindings=List.of(new PeerRegistry.Binding(){
                public int callbackPort(){return http.getAddress().getPort();}
                public String alias(){return "temporary";}
                public String teamId(){return team;}
                public String principal(){return "peer-test";}
                public java.net.URI endpoint(){return java.net.URI.create(endpoint);}
                public String token(){return out;}
                public Instant validUntil(){return now.plusSeconds(600);}
            });
            db.db.update("""
                insert into pm_collab_grant_scope(team_id,revision,subject_type,subject_id,line_code,env_code,action_code,valid_until)
                values(?,1,'USER',?,'A','TEST','REMOTE',?)
                """,team,lead.user(),cmd.now().plusDays(1));
            var remote=items.create(lead,new NewItem(id(),null,team,"REMOTE_CHECK",scope,request().window(),
                    "worker","reviewer","合成材料",List.of("A","B"),"NORMAL",request().dueAt()));
            var start=new PeerRegistry.Remote(id(),1L,peer,null,input,null);
            long priorCallbacks=db.count("select count(*) from pm_collab_receipt where consumer='callback'");
            var awaiting=approvedRemote(registry,remote.id(),"remote-attempts",start);
            assertEquals("INPUT_REQUIRED",awaiting.status());
            assertEquals("PENDING",registry.remote(lead,remote.id(),"remote-attempts",start).status());
            var taskId=db.value("select task_id from pm_collab_remote_link where attempt_id=?",awaiting.id());
            assertEquals(2,db.count("select count(*) from pm_collab_receipt where consumer='callback'")-priorCallbacks);
            callbacks.sweep();
            assertEquals("INPUT_REQUIRED",db.attempt(awaiting.id(),false).status());
            System.out.println("C15 HTTP bad credentials rejected, three hints coalesced, authoritative poll INPUT_REQUIRED");
            var completed=approvedRemote(registry,awaiting.id(),"input",new PeerRegistry.Remote(id(),awaiting.version(),peer,taskId,supplied,null));
            assertEquals("SUCCEEDED",completed.status());
            var original=db.artifact(db.item(remote.id(),false).activeArtifactId());
            assertThrows(Rejected.class,()->items.act(lead,remote.id(),"reviews",review(original,"ACCEPT")));
            var back=items.act(lead,remote.id(),"reviews",review(original,"RETURN"));
            var retry=new PeerRegistry.Remote(id(),back.version(),peer,taskId,
                    new EvidenceProtocol.Input("check-evidence","demo-7",List.of("A","B"),List.of("A","B")),null);
            var fixed=approvedRemote(registry,remote.id(),"remote-attempts",retry);
            assertEquals("SUCCEEDED",fixed.status());
            var corrected=db.artifact(db.item(remote.id(),false).activeArtifactId());
            assertEquals(original.id(),corrected.previousId());
            assertNotEquals(original.sourceRef(),corrected.sourceRef());
            assertEquals("ACCEPTED",items.act(lead,remote.id(),"reviews",review(corrected,"ACCEPT")).status());
            assertEquals(2,queries.artifacts(lead,remote.id()).size());
            System.out.println("C13 WorkHub item="+remote.id()+" RETURN V1="+original.sourceRef()+" ACCEPT V2="+corrected.sourceRef());
            for(int k=0;k<3;k++) System.out.println(peerLine(process));
            db.db.update("update pm_collab_quota set max_runs=3,max_seconds=45 where team_id=?",team);
            var dropped=items.create(lead,new NewItem(id(),null,team,"REMOTE_CHECK",scope,request().window(),
                    "worker","reviewer","合成断线",List.of("A"),"NORMAL",request().dueAt()));
            var unconfirmed=assertThrows(Rejected.class,()->approvedRemote(registry,dropped.id(),"remote-attempts",
                    new PeerRegistry.Remote(id(),1L,peer,null,lost,null)));
            assertEquals(503,unconfirmed.status);
            assertFalse(Thread.currentThread().isInterrupted(), "测试线程中断不能视为模拟断线");
            assertEquals(1,db.count("select count(*) from pm_collab_remote_message where item_id=? and direction='OUT' and state='UNKNOWN'",dropped.id()));
            var missing=peerLine(process).split(" ")[4];
            String attempt=dropped.attemptId();
            assertEquals("UNKNOWN",db.attempt(attempt,false).status());
            assertEquals(45,db.count("select reserved_seconds from pm_collab_quota where team_id=?",team));
            long oldPid=process.pid();
            process.destroyForcibly().waitFor();
            config.put("port",Integer.toString(java.net.URI.create(endpoint).getPort()));
            process=launch(config);
            assertEquals(endpoint,peerLine(process));
            config.remove("port");
            System.out.println("C15 restart peer pid "+oldPid+" -> "+process.pid()+" persisted lost task="+missing);
            // 在协议回执提交与业务关联之间模拟中断，重入服务不得再发送一次。
            assertEquals("INPUT_REQUIRED",protocol.recover(dropped.id(),missing,out).state());
            var joined=registry.remote(lead,attempt,"recover",new PeerRegistry.Remote(id(),
                    db.item(dropped.id(),false).version(),peer,missing,null,null));
            assertEquals("INPUT_REQUIRED",joined.status());
            assertEquals("CANCELED",registry.remote(lead,attempt,"cancel",
                    new PeerRegistry.Remote(id(),joined.version(),peer,missing,null,null)).status());
            assertEquals(1,db.count("select count(*) from pm_collab_remote_message where item_id=?",dropped.id()));
            assertEquals(1,db.count("select count(*) from pm_collab_ledger where attempt_id=?",attempt));
            System.out.println("C15 interrupted after durable reply, relinked "+missing+" canceled, one reservation, actual usage unknown");
            var changes=new OrganizationChanges(cmd,acl);
            var charge=changes.request(lead,new OrganizationChanges.Request(id(),1L,team,"USAGE","合成回执",null,null,null,7L,null,attempt,true,"receipt-319"));
            var vote=new OrganizationChanges.Vote(id(),1L,db.value("select digest from pm_collab_change where id=?",charge.id()),"复核",true);
            var beta=Subject.human("beta");
            assertEquals(changes.vote(beta,charge.id(),vote),changes.vote(beta,charge.id(),vote));
            assertEquals(7,db.count("select used_seconds from pm_collab_quota where team_id=?",team));
            assertEquals(30,db.count("select reserved_seconds from pm_collab_quota where team_id=?",team));
            System.out.println("C18 canceled remote manually settled once 7s, other unknown reservations remain 30s");
            protocol.bindIntake("test-in",item,lead,acl);
            var endpointIn=new EvidenceEndpoint(protocol,List.of(
                    new EvidenceEndpoint.Identity("test-in",item,hash(config.get("in")),Instant.now().plusSeconds(60)),
                    new EvidenceEndpoint.Identity("test-other",item,hash(config.get("other")),Instant.now().plusSeconds(60))),
                    json,Clock.systemUTC());
            http.createContext("/",endpointIn);
            config.put("role","client");
            var reverse=launch(config);
            try {
                assertTrue(reverse.waitFor(15,TimeUnit.SECONDS));
                System.out.println("C14 "+reverse.inputReader().lines().toList());
                assertEquals(2,db.count("select count(*) from pm_collab_inbound where peer_id=?",peer));
                assertEquals(1,db.count("select count(*) from pm_collab_inbound n join pm_collab_item i on n.item_id=i.id where n.peer_id=? and i.status='CANCELED'",peer));
                String rotated=id();
                endpointIn.rotate(List.of(new EvidenceEndpoint.Identity("test-in",item,hash(rotated),Instant.now().plusSeconds(60))));
                for(String credential:List.of(config.get("in"),rotated)) {
                    var req=java.net.http.HttpRequest.newBuilder(java.net.URI.create(base+"/tasks"))
                            .header("Authorization","Bearer "+credential).header("A2A-Version","1.0").build();
                    assertEquals(credential.equals(rotated)?200:401,java.net.http.HttpClient.newBuilder()
                            .proxy(java.net.http.HttpClient.Builder.NO_PROXY).build().send(req,java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode());
                }
                System.out.println("C14 dynamic children=2 canceled=1 key rotation old=401 new=200");
                assertEquals(0,reverse.exitValue());
            } finally {reverse.destroyForcibly();}
        } finally {http.stop(0);process.destroyForcibly();}
    }

    @Test void c16c17() {
        var parents=new HashMap<String,String>();
        parents.put("1",null);
        for(int n=2;n<=6;n++) parents.put(""+n,""+(n-1));
        assertEquals(5,Organization.path(parents,"5").size());
        assertThrows(Rejected.class,()->Organization.path(parents,"6"));
        parents.put("1","2");
        assertThrows(Rejected.class,()->Organization.path(parents,"2"));
        String parent=makeTeam("INSPECTION");
        db.db.update("update pm_collab_team set parent_id=? where id=?",parent,team);
        String item=items.create(lead,request()).id();
        db.db.update("insert into pm_collab_policy values(?,1,'ASSIGN','A','TEST',2,?,'policy-admin',?)",
                team,cmd.now().plusDays(2),cmd.now());
        var governance=new Governance(cmd,acl);
        String payload=hash("frozen");
        String key=governance.propose(lead,item,"ASSIGN","worker",payload).id();
        String digest=db.value("select frozen_hash from pm_collab_approval where id=?",key);
        var alpha=Subject.human("alpha");
        var beta=Subject.human("beta");
        var first=new Governance.Decision(id(),1L,"APPROVE","ok",digest);
        assertThrows(Rejected.class,()->governance.decide(lead,key,first));
        assertEquals("PENDING",governance.decide(alpha,key,first).status());
        var second=new Governance.Decision(id(),2L,"APPROVE","ok",digest);
        assertThrows(Rejected.class,()->governance.decide(alpha,key,second));
        assertEquals("APPROVED",governance.decide(beta,key,second).status());
        assertThrows(Rejected.class,()->governance.consume(key,"changed",payload));
        governance.consume(key,"worker",payload);
        assertThrows(Rejected.class,()->governance.consume(key,"worker",payload));
        assertEquals(1,queries.list(lead,team,null,1,20).total());
        db.db.update("update pm_collab_team set enabled=false where id=?",parent);
        assertFalse(acl.allowed(lead,team,scope,"VIEW"));
        assertEquals(0,queries.list(lead,team,null,1,20).total());
        System.out.println("C16 revoked parent="+parent+" C17 approved once="+key);
    }

    @Test void c17ApproverReplacement() {
        var gov=new Governance(cmd,acl);
        String key=items.create(lead,request()).id();
        gov.publish(lead,new Governance.Rule(id(),0L,team,scope,"ASSIGN",2,now.plusSeconds(3600)));
        String payload=hash("test");
        var old=gov.propose(lead,key,"ASSIGN","worker",payload).id();
        var original=db.value("select frozen_hash from pm_collab_approval where id=?",old);
        gov.decide(Subject.human("alpha"),old,new Governance.Decision(id(),1L,"APPROVE","初审",original));
        db.db.update("update pm_collab_grant_scope set subject_id='新审核人' where team_id=? and subject_id='alpha'",team);
        var second=Subject.human("beta");
        assertThrows(Rejected.class,()->gov.decide(second,old,new Governance.Decision(id(),2L,"APPROVE","旧票",original)));
        gov.publish(lead,new Governance.Rule(id(),1L,team,scope,"ASSIGN",2,now.plusSeconds(3600)));
        var next=gov.propose(lead,key,"ASSIGN","worker",payload).id();
        var digest=db.value("select frozen_hash from pm_collab_approval where id=?",next);
        assertNotEquals(original,digest);
        var replacement=Subject.human("新审核人");
        assertThrows(Rejected.class,()->gov.decide(replacement,next,new Governance.Decision(id(),1L,"APPROVE","旧摘要",original)));
        gov.decide(replacement,next,new Governance.Decision(id(),1L,"APPROVE","重新核验",digest));
        assertThrows(Rejected.class,()->gov.decide(replacement,next,new Governance.Decision(id(),2L,"APPROVE","重复人",digest)));
        gov.decide(second,next,new Governance.Decision(id(),2L,"APPROVE","独立复核",digest));
        assertThrows(Rejected.class,()->gov.consume(old,"worker",payload));
        gov.consume(next,"worker",payload);
        assertThrows(Rejected.class,()->gov.consume(next,"worker",payload));
        System.out.println("C17 L2 replaced approver, revoked vote and stale digest rejected, independent new decision consumed once");
    }

    @Test void c17Revalidate() {
        var gov=new Governance(cmd,acl);
        var item=items.create(lead,request()).id();
        gov.publish(lead,new Governance.Rule(id(),0L,team,scope,"ASSIGN",1,now.plusSeconds(100000)));
        String payload=hash("test");
        var approval=gov.propose(lead,item,"ASSIGN","worker",payload);
        String digest=db.value("select frozen_hash from pm_collab_approval where id=?",approval.id());
        var decision=new Governance.Decision(id(),1L,"APPROVE","同意",digest);
        gov.decide(Subject.human("alpha"),approval.id(),decision);
        var tomorrow=new CollaborationCommands(db,cmd.switches,json,new DataSourceTransactionManager(source),
                Clock.fixed(now.plusSeconds(86401),ZoneOffset.UTC));
        assertThrows(Rejected.class,()->new Governance(tomorrow,new CollaborationAccess(access,agents,tomorrow))
                .consume(approval.id(),"worker",payload));
        db.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=? and subject_id='alpha'",cmd.now(),team);
        assertThrows(Rejected.class,()->gov.consume(approval.id(),"worker",payload));
        gov.publish(lead,new Governance.Rule(id(),1L,team,scope,"ASSIGN",-1,now.plusSeconds(300)));
        assertThrows(Rejected.class,()->gov.propose(lead,item,"ASSIGN","worker",payload));
        assertEquals(0,db.count("select count(*) from pm_collab_outbox where item_id=? and event_type='APPROVED_INTENT'",item));
        System.out.println("C17 expired, revoked and prohibited, approved intents=0");
    }

    @Test void c18Changes() {
        var changes=new OrganizationChanges(cmd,acl);
        var beta=Subject.human("beta");
        var request=new OrganizationChanges.Request(id(),1L,team,"QUOTA","合成调额","2026-12","NORMAL",3L,180L,null,null,null,null);
        var pending=changes.request(lead,request);
        assertEquals(pending,changes.request(lead,request));
        var digest=db.value("select digest from pm_collab_change where id=?",pending.id());
        var vote=new OrganizationChanges.Vote(id(),1L,digest,"核对一致",true);
        assertThrows(Rejected.class,()->changes.vote(lead,pending.id(),vote));
        assertThrows(Rejected.class,()->changes.vote(Subject.human("alpha"),pending.id(),vote));
        assertEquals("APPLIED",changes.vote(beta,pending.id(),vote).status());
        assertEquals("APPLIED",changes.vote(beta,pending.id(),vote).status());
        assertEquals(3,db.count("select max_runs from pm_collab_quota where team_id=?",team));
        var z=changes.request(lead,new OrganizationChanges.Request(id(),1L,team,"ZONE","时区",null,null,null,null,"America/New_York",null,null,null));
        var zv=new OrganizationChanges.Vote(id(),1L,db.value("select digest from pm_collab_change where id=?",z.id()),"确认",true);
        changes.vote(beta,z.id(),zv);
        assertEquals("America/New_York",OrganizationChanges.zone(cmd,team,ZoneOffset.UTC).getId());
        var before=db.team(team,false);
        var expanded=teams.save(lead,team,new TeamInput(id(),1L,team,"INSPECTION","reviewer",lead.user(),instant(before.validUntil()),
                true,false,null,List.of(new Grant("USER","new-user",scope,List.of("VIEW"),null))));
        assertEquals("PENDING",expanded.status());
        assertFalse(acl.allowed(Subject.human("new-user"),team,scope,"VIEW"));
        var gv=new OrganizationChanges.Vote(id(),1L,db.value("select digest from pm_collab_change where id=?",expanded.id()),"扩权",true);
        db.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=? and subject_id='beta'",cmd.now(),team);
        assertThrows(Rejected.class,()->changes.vote(beta,expanded.id(),gv));
        assertFalse(acl.allowed(Subject.human("new-user"),team,scope,"VIEW"));
        System.out.println("C17 C18 quota replay, zone, self/unauthorized and revoked grant approval blocked");
    }

    @Test void c18() throws Exception {
        var ledger=new QuotaLedger(cmd,acl);
        var zone=ZoneId.of("Asia/Shanghai");
        var attempts=List.of(items.create(lead,request()).attemptId(),items.create(lead,request()).attemptId());
        db.db.update("insert into pm_collab_quota(team_id,period_key,pool,max_runs,max_seconds) values(?,'2026-12','NORMAL',1,100)",team);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var both=attempts.stream().map(a->pool.submit(()->{
                try {ledger.reserve(a,zone,60); return a;}
                catch (Rejected e) {assertEquals(429,e.status);return "";}
            })).toList();
            var winner=both.getFirst().get()+both.getLast().get();
            assertTrue(attempts.contains(winner));
            ledger.settle(winner,true,null,null);
            assertEquals(60,db.count("select reserved_seconds from pm_collab_quota where team_id=?",team));
            ledger.settle(winner,true,35L,null);
            ledger.settle(winner,true,35L,null);
            assertEquals(1,db.count("""
                select count(*) from pm_collab_quota where team_id=? and used_runs=1 and used_seconds=35
                and reserved_runs=0 and reserved_seconds=0 and max_seconds-used_seconds=65
                """,team));
            assertEquals(2,db.count("select count(*) from pm_collab_ledger where attempt_id=? and amount is null",winner));
            var nextMonth=new CollaborationCommands(db,cmd.switches,json,new DataSourceTransactionManager(source),
                    Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"),ZoneOffset.UTC));
            db.db.update("insert into pm_collab_quota(team_id,period_key,pool,max_runs,max_seconds) values(?,'2027-01','NORMAL',1,100)",team);
            new QuotaLedger(nextMonth,acl).settle(winner,true,35L,null);
            assertEquals(0,db.count("select used_runs from pm_collab_quota where team_id=? and period_key='2027-01'",team));
            System.out.println("C18 winner="+winner+" used=35 available=65 reserved=0 price=unknown");
        }
    }

    @Test void c19() {
        var metrics=QualityMetrics.of(10,8,List.of(2L,4L,6L,12L),List.of(40L));
        assertEquals(80.0,metrics.percent());
        assertEquals(5.0,metrics.median());
        assertEquals(12L,metrics.p95());
        assertNull(QualityMetrics.of(0,0,List.of(),List.of()).percent());
        var group=java.util.stream.IntStream.rangeClosed(1,21).mapToObj(String::valueOf).toList();
        var accepted=QualityMetrics.sample("accepted",group);
        assertEquals(accepted,QualityMetrics.sample("accepted",group.reversed()));
        assertEquals(3,accepted.size());
        assertEquals(1,QualityMetrics.sample("returned",group.subList(0,5)).size());
        System.out.println("C19 "+metrics+" samples="+accepted);
    }

    @Test void c01noTokenAndRevoked() {
        var handoff=new TeamHandoff(cmd,acl);
        var tools=new CollaborationTools(agents,cmd,acl,teams,items,queries,handoff,new CollaborationInbox(cmd,acl),evidence);
        assertTrue(tools.visible(null).isEmpty());
        assertTrue(tools.visible("invalid").isEmpty());
        assertThrows(Rejected.class,()->tools.call(null,"list_team_members",null));
        verify(agents,never()).listActiveRunAgentIds();
        var in=request();
        var key=items.create(lead,in).id();
        String empty=makeTeam("INSPECTION");
        db.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=?",cmd.now(),empty);
        assertEquals(0,queries.list(lead,empty,null,1,20).total());
        assertThrows(Rejected.class,()->acl.authorize(lead,empty,scope,"ASSIGN"));
        db.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=? and subject_id=?",cmd.now(),team,lead.user());
        assertThrows(Rejected.class,()->items.create(lead,in));
        assertThrows(Rejected.class,()->queries.detail(lead,key));
        assertEquals(0,queries.list(lead,team,null,1,20).total());
    }

    @Test void c03missingFailedAndQuarantine() {
        items.create(lead,request());
        var busy=items.create(lead,request());
        db.db.update("update pm_collab_attempt set status='RUNNING' where id=?",busy.attemptId());
        for(var expected:List.of("FAILED","MISSING_RESULT","QUARANTINED")) {
            var result=items.create(lead,request());
            var run=mock(AgentRunEntity.class);
            var runId=id();
            when(run.id()).thenReturn(runId);
            when(run.agentId()).thenReturn("worker");
            when(run.status()).thenReturn(expected.equals("FAILED")?"FAILED":"COMPLETED");
            db.db.update("insert into pm_collab_run_link values(?,?,?,?,?,?)",runId,result.attemptId(),result.id(),id(),"INSPECTION",cmd.now());
            if(expected.equals("QUARANTINED")) {
                var report=json.readTree("{\"reportType\":\"INSPECTION\",\"scope\":{\"businessLines\":[\"B\"],\"environments\":[\"TEST\"]}}");
                cmd.transaction(()->{evidence.capture(run,report);return null;});
            }
            evidence.finish(run);
            assertEquals(expected,db.attempt(result.attemptId(),false).status());
            assertTrue(queries.artifacts(lead,result.id()).isEmpty());
            assertEquals(0,db.count("select count(*) from pm_collab_effect where run_id=?",runId));
        }
        var rows=queries.list(lead,team,null,1,20).items();
        assertEquals(5,rows.size());
        assertEquals(Set.of("QUEUED","RUNNING","FAILED","MISSING_RESULT","QUARANTINED"),
                rows.stream().map(i->i.get("attemptState")).collect(java.util.stream.Collectors.toSet()));
        assertTrue(rows.stream().allMatch(i->"worker".equals(i.get("assigneeAgentId")) && "reviewer".equals(i.get("reviewerAgentId"))));
        assertEquals(0,db.count("select count(*) from pm_collab_plan where team_id=?",team));
        System.out.println("C03 five states, assignee and reviewer on each list response, no new schedule");
    }

    @Test void c05facts() {
        var key=items.create(lead,request()).id();
        var locator=id();
        for(int round=0;round<3;round++) {
            var i=db.item(key,false);
            var run=mock(AgentRunEntity.class);
            var runId=id();
            when(run.id()).thenReturn(runId);
            when(run.agentId()).thenReturn("worker");
            when(run.status()).thenReturn("COMPLETED");
            String agentConfig=agents.findAgent("worker").configurationJson();
            when(run.configurationJson()).thenReturn(agentConfig);
            db.db.update("insert into pm_collab_run_link values(?,?,?,?,?,?)",runId,i.attemptId(),key,id(),"INSPECTION",cmd.now());
            var finding=Map.of("key","fault","signature","demo","domain","BUSINESS_MONITOR","verificationStatus",
                    round==0?"UNVERIFIED":"VERIFIED","disposition","OPEN","severity","P0");
            var report=Map.of("reportType","INSPECTION","scope",Map.of("businessLines",List.of("A"),
                    "environments",List.of("TEST"),"window",Map.of("from",now.minusSeconds(3600).toString(),"to",now.toString())),
                    "findings",List.of(finding),"evidence",List.of(Map.of("source","demo","targetType","FINDING",
                    "targetKey","fault","locator",locator,"result","version"+round)));
            cmd.transaction(()->{evidence.capture(run,json.readTree(cmd.encode(report)));return null;});
            evidence.finish(run);
            assertEquals(round==1,evidence.permits(runId,"fault","TICKET"));
            assertEquals(round==1,evidence.permits(runId,"fault","ALERT"));
            if(round<2) items.act(lead,key,"reviews",review(db.artifact(db.item(key,false).activeArtifactId()),"RETURN"));
        }
        assertEquals(1,db.count("select count(*) from pm_collab_finding_link where item_id=? and relation_type='PROMOTED'",key));
    }

    @Test void c06c07digest() {
        var plans=new PatrolPlans(cmd,acl,items);
        var due=cmd.now().minusMinutes(5);
        var first=items.create(lead,request()).id();
        var second=items.create(lead,request()).id();
        String last=items.create(lead,request()).id();
        db.db.update("update pm_collab_item set original_due_at=?,due_at=? where team_id=?",due,due,team);
        var a=deliver(first,true);
        items.act(lead,first,"reviews",review(a,"ACCEPT"));
        deliver(second,true);
        plans.reconcile();
        plans.reconcile();
        assertEquals(1,db.count("select count(*) from pm_collab_outbox where item_id=? and event_type='DUE_MISSED'",last));
        for(int n=0;n<12 && db.count("select count(*) from pm_collab_digest where team_id=? and cutoff_at=?",team,due)==0;n++) queries.reconcileDigests();
        queries.reconcileDigests();
        assertEquals(1,db.count("select count(*) from pm_collab_digest where team_id=? and cutoff_at=?",team,due));
        System.out.println("C06 C07 five minutes missing one notice, auto digest unique "+team);
        var r=queries.digest(lead,new DigestInput(id(),null,team,now,"截止快照"));
        assertEquals(3,((Number)queries.overview(lead,team,null,null).get("due")).intValue());
        var initial=(PatrolPolicy.Summary)queries.digests(lead,r.id()).getFirst().get("summary");
        assertEquals(3,initial.due());
        assertEquals(2,initial.delivered());
        assertEquals(1,initial.accepted());
        deliver(last,true);
        var revision=queries.digest(lead,new DigestInput(id(),null,team,now,"同截止更正"));
        assertEquals(2,revision.version());
        assertEquals(3,((PatrolPolicy.Summary)queries.digests(lead,revision.id()).getFirst().get("summary")).delivered());
        assertEquals(initial,queries.digests(lead,r.id()).getFirst().get("summary"));
        assertTrue(queries.digests(Subject.human("outsider"),r.id()).isEmpty());
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods=false)
    @org.springframework.web.servlet.config.annotation.EnableWebMvc
    static class LocalMvc {}

    @Test @EnabledIfEnvironmentVariable(named="WH319_BROWSER",matches="isolated")
    void c04BrowserReview() throws Exception {
        db.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=?",cmd.now(),team);
        executorAlias="周霖";
        reviewerAlias="林悦";
        team=makeTeam("INSPECTION");
        var key=items.create(lead,request()).id();
        var v1=deliver(key,false);
        items.act(lead,key,"reviews",review(v1,"RETURN"));
        var v2=deliver(key,true);
        openTicket(v2);
        db.db.update("update pm_collab_team set name=? where id=?","结算巡检组 · "+team.substring(0,4),team);
        db.db.update("update pm_collab_item set objective='订单退款对账 · 核实差异' where id=?",key);
        var otherKey=items.create(lead,new NewItem(id(),null,team,"SPECIAL_INSPECTION",other,request().window(),executorAlias,reviewerAlias,
                "库存中心 · 检查出入库差异",List.of("A","B"),"NORMAL",now.plusSeconds(900))).id();
        var ok=items.create(lead,request()).id();
        db.db.update("update pm_collab_item set objective='结算批次 · 核查失败明细' where id=?",ok);
        var ready=deliver(ok,true);
        var parent=items.create(lead,request()).id();
        db.db.update("update pm_collab_item set objective='支付渠道 · 查询回执缺口' where id=?",parent);
        db.db.update("update pm_collab_item set due_at=?,original_due_at=? where team_id=?",cmd.now(),cmd.now(),team);
        queries.digest(lead,new DigestInput(id(),null,team,now,"首次汇总"));
        // 同一截止的追溯更正，仅改变验收结论。
        items.act(lead,ok,"reviews",review(ready,"ACCEPT"));
        queries.digest(lead,new DigestInput(id(),null,team,now,"早班交接"));
        String receiver=makeTeam("DEVELOPMENT");
        db.db.update("update pm_collab_team set name=? where id=?","支付研发组 · "+receiver.substring(0,4),receiver);
        assertNotNull(otherKey);
        var handoff=new TeamHandoff(cmd,acl);
        handoff.items=items;
        db.db.update("update pm_collab_grant_scope set subject_id='孟宁' where team_id=? and subject_id='alpha'",team);
        var assist=approvedHelp(handoff,parent,new TeamHandoff.Request(id(),1L,receiver,
                "核对支付渠道回执缺口，仅共享脱敏差异摘要",now.plusSeconds(900),List.of("payments/api","payments/worker")));
        for(String action:List.of("AUDIT","EXPORT")) db.db.update("""
                insert into pm_collab_grant_scope select team_id,revision,subject_type,subject_id,line_code,env_code,?,valid_until,revoked_at
                from pm_collab_grant_scope where team_id=? and subject_id=? and action_code='VIEW'
                """,action,team,lead.user());
        db.db.update("insert into pm_collab_grant_scope select team_id,revision,subject_type,subject_id,line_code,env_code,'APPROVE',valid_until,revoked_at from pm_collab_grant_scope where team_id=? and subject_id=? and action_code='VIEW'",team,lead.user());
        var inbox=new CollaborationInbox(cmd,acl);
        for(int batch=0;batch<5;batch++) inbox.drain();
        var server=new org.apache.catalina.startup.Tomcat();
        var folder=java.nio.file.Files.createTempDirectory("wh319").toString();
        server.setBaseDir(folder);
        server.setPort(0);
        server.getConnector().setProperty("address","127.0.0.1");
        var context=server.addContext("",folder);
        var web=new org.springframework.web.context.support.AnnotationConfigWebApplicationContext();
        web.register(LocalMvc.class);
        web.addBeanFactoryPostProcessor(factory->{
            factory.registerSingleton("controller",new cn.aslight.workhub.controller.agent.CollaborationController(
                    teams,new PatrolPlans(cmd,acl,items),items,queries));
            factory.registerSingleton("governance",new cn.aslight.workhub.controller.agent.GovernanceController(
                    new Governance(cmd,acl),new CollaborationAudit(cmd,acl),new QualitySamples(cmd,acl)));
            factory.registerSingleton("handoff",new cn.aslight.workhub.controller.agent.HandoffController(
                    inbox,handoff,null));
            factory.registerSingleton("errors",new cn.aslight.workhub.controller.agent.CollaborationErrors());
        });
        var token=id();
        var controller=new org.springframework.web.servlet.DispatcherServlet(web) {
            @Override protected void doService(jakarta.servlet.http.HttpServletRequest req,
                    jakarta.servlet.http.HttpServletResponse res) throws Exception {
                if (!("Bearer "+token).equals(req.getHeader("Authorization"))) {res.sendError(401);return;}
                super.doService(new jakarta.servlet.http.HttpServletRequestWrapper(req) {
                    @Override public java.security.Principal getUserPrincipal() {
                        return new org.springframework.security.authentication.TestingAuthenticationToken(
                                lead.user(),null,"agent:view","agent:task:operate");
                    }
                },res);
                if ("POST".equals(req.getMethod())) inbox.drain();
            }
        };
        org.apache.catalina.startup.Tomcat.addServlet(context,"mvc",controller).setLoadOnStartup(1);
        context.addServletMappingDecoded("/","mvc");
        try {
            server.start();
            var process=new ProcessBuilder("python3","../../workhub-web/tests/patrol-http.py").inheritIO()
                    .redirectInput(ProcessBuilder.Redirect.PIPE).start();
            try(var writer=process.outputWriter()){
                writer.write(server.getConnector().getLocalPort()+" "+key+" "+lead.user()+" "+token+" "+team+"\n");
            }
            if (!process.waitFor(100,TimeUnit.SECONDS)) process.destroyForcibly();
            assertEquals(0,process.waitFor());
            assertEquals("ACCEPTED",db.item(key,false).status());
            assertEquals(1,db.count("select count(*) from pm_collab_review where artifact_id=? and decision='ACCEPTED'",v2.id()));
            assertEquals(0,db.count("select count(*) from pm_collab_inbox where item_id=? and event_type='ARTIFACT_READY' and handled_at is null",key));
            assertEquals(1,db.count("select count(*) from pm_collab_change where team_id=? and kind='ZONE' and status='PENDING'",team));
            assertTrue(db.count("select count(*) from pm_collab_audit where actor_ref=? and action_code='EXPORT'",lead.ref())>0);
            System.out.println("C17 C19 Chromium requested zone change and exported scoped audit");
            var child=db.value("select child_id from pm_collab_assist where id=? and status='ACCEPT'",assist.id());
            assertNotNull(child);
            assertEquals("DEV_REVIEW",db.item(child,false).kind());
            assertEquals(parent,db.item(child,false).parentId());
            System.out.println("C10 Chromium accepted assist "+assist.id()+" linked to "+child);
            System.out.println("C04 Chromium → Tomcat → Spring MVC → MySQL V2 ACCEPTED once "+key);
        } finally {server.stop();server.destroy();}
    }

    @Test void c01c04AutoReview() {
        db.db.update("update pm_collab_team set auto_review=true where id=?",team);
        db.db.update("""
            insert into pm_collab_grant_scope(team_id,revision,subject_type,subject_id,line_code,env_code,action_code,valid_until)
            values(?,1,'AGENT','reviewer','A','TEST','VIEW',?)
            """,team,cmd.now().plusDays(1));
        String key=items.create(lead,request()).id();
        var runtime=new PatrolExecution(cmd,acl,agents,null,null,new PatrolPlans(cmd,acl,items),evidence);
        runtime.tools=new CollaborationTools(agents,cmd,acl,teams,items,queries,null,new CollaborationInbox(cmd,acl),evidence);
        for(int n=1;n<=2;n++) {
            var art=deliver(key,n==2);
            var a=db.one(Attempt.class,"select * from pm_collab_attempt where artifact_id=? and purpose='REVIEW'",art.id());
            assertEquals("QUEUED",a.status());
            var run=mock(AgentRunEntity.class);
            String rid=id(),token=id(),owner=id();
            when(run.id()).thenReturn(rid);
            when(run.agentId()).thenReturn("reviewer");
            when(run.requestedBy()).thenReturn("reviewer-owner");
            when(run.status()).thenReturn("RUNNING");
            when(run.ownerToken()).thenReturn(owner);
            when(run.toolToken()).thenReturn(token);
            when(run.leaseUntil()).thenReturn(cmd.now().plusMinutes(1));
            when(run.specificationJson()).thenReturn(cmd.encode(new AgentRunSpec("review",List.of(scope))));
            when(run.providerBindingJson()).thenReturn(cmd.encode(new AgentProviderBinding(1L,"API","demo",1)));
            when(agents.lockRun(rid)).thenReturn(run);
            when(agents.findActiveRunByToolToken(token)).thenReturn(run);
            db.db.update("insert into pm_collab_run_link values(?,?,?,?,?,?)",rid,a.id(),key,id(),"REVIEW",cmd.now());
            db.db.update("update pm_collab_attempt set status='RUNNING' where id=?",a.id());
            assertEquals(Set.of("list_team_members","list_collaboration_items","get_collaboration_artifact",
                    "review_collaboration_artifact","list_collaboration_inbox","mark_collaboration_notice_read"),runtime.tools.visible(token));
            new CollaborationInbox(cmd,acl).drain();
            var query=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            var inbox=(Page<?>)runtime.tools.call(token,"list_collaboration_inbox",query);
            assertEquals(1,inbox.total());
            var notice=(Map<?,?>)inbox.items().getFirst();
            assertEquals(key,notice.get("itemId"));
            assertEquals("ARTIFACT_READY",notice.get("eventType"));
            assertNull(notice.get("readAt"));
            assertNull(notice.get("handledAt"));
            var mark=query.objectNode().put("id",notice.get("id").toString())
                    .put("command",cmd.encode(new CollaborationInbox.Read(id(),(Long)notice.get("version"))));
            assertEquals("READ",((Result)runtime.tools.call(token,"mark_collaboration_notice_read",mark)).status());
            assertEquals(1,db.count("select count(*) from pm_collab_inbox where id=? and read_at is not null and handled_at is null",notice.get("id")));
            when(run.leaseUntil()).thenReturn(cmd.now());
            assertTrue(runtime.tools.visible(token).isEmpty());
            assertThrows(Rejected.class,()->runtime.tools.call(token,"list_collaboration_inbox",query));
            when(run.leaseUntil()).thenReturn(cmd.now().plusMinutes(1));
            assertThrows(Rejected.class,()->runtime.submit(run,"wrong","{}"));
            String proposal=cmd.encode(Map.of("decision",n==1?"RETURN":"ACCEPT","reason","核对","missingEvidence",List.of("A")));
            runtime.submit(run,owner,proposal);
            assertTrue(runtime.tools.visible(token).isEmpty());
            assertThrows(Rejected.class,()->runtime.tools.call(token,"mark_collaboration_notice_read",mark));
            when(run.status()).thenReturn("COMPLETED");
            evidence.finish(run);
            assertEquals("SUCCEEDED",db.attempt(a.id(),false).status());
            assertEquals(n==1?"RETURNED":"ACCEPTED",db.item(key,false).reviewState());
        }
        assertEquals(4,db.count("select count(*) from pm_collab_attempt where item_id=?",key));
        System.out.println("C01 C04 auto review tool V1 RETURN V2 ACCEPT 4 attempts "+key);
    }

    @Test void c08FreezeAndPurge() {
        var key=items.create(lead,request()).id();
        var art=deliver(key,true);
        var conversation=db.value("select conversation_id from pm_collab_run_link where item_id=?",key);
        items.act(lead,key,"reviews",review(art,"ACCEPT"));
        evidence.guard("worker",conversation);
        items.hold(lead,key,review(art,"FREEZE"));
        assertThrows(Rejected.class,()->evidence.guard("worker",conversation));
        db.db.update("update pm_collab_item set closed_at=? where id=?",cmd.now().minusDays(8),key);
        evidence.purge(7);
        assertNotNull(db.artifact(art.id()).snapshot());
        items.hold(lead,key,review(art,"RELEASE"));
        evidence.purge(0);
        assertNotNull(db.artifact(art.id()).snapshot());
        evidence.purge(7);
        assertNull(db.artifact(art.id()).snapshot());
        assertEquals(art.contentHash(),db.artifact(art.id()).contentHash());
        assertEquals(1,db.count("select count(*) from pm_collab_audit where item_id=? and action_code='PURGE'",key));
        System.out.println("C08 frozen → release → purge, digest/audit retained "+key);
    }

    @Test void c02RollbackSkipAndMerge() {
        var plans=new PatrolPlans(cmd,acl,items);
        var agent=agents.findAgent("worker");
        db.db.update("update pm_collab_plan set enabled=false,active_agent=null where active_agent='worker'");
        var plan=plans.save(lead,null,new PlanInput(id(),null,team,"worker",scope,List.of("A"),"Asia/Shanghai",60,true,now,1L));
        var two=agent.nextRunAt().plusHours(1);
        assertThrows(IllegalStateException.class,()->cmd.transaction(()->{
            plans.claim(agent,false,two);
            throw new IllegalStateException("模拟派发意图事务中断");
        }));
        assertEquals(0,db.count("select count(*) from pm_collab_due where plan_id=? and state<>'PLANNED'",plan.id()));
        assertTrue(cmd.transaction(()->plans.claim(agent,true,two)));
        assertEquals(2,db.count("select count(*) from pm_collab_due where plan_id=? and state='MISSED'",plan.id()));
        assertTrue(cmd.transaction(()->plans.claim(agent,false,two.plusHours(2))));
        assertEquals(1,db.count("select count(*) from pm_collab_due where plan_id=? and state='MISSED' and `merged_into` is not null",plan.id()));
        assertEquals(1,db.count("select count(*) from pm_collab_item where team_id=? and attempt_id is not null",team));
        System.out.println("C02 rollback=0 SKIP=2 merged=1 enqueued intent=1 "+plan.id());
    }

    String openTicket(Artifact report) throws Exception {
        var fixture=java.nio.file.Files.readString(java.nio.file.Path.of("src/test/runtime319.sql"));
        int table=fixture.indexOf("CREATE TABLE IF NOT EXISTS `pm_iteration_ticket`");
        db.db.execute(fixture.substring(table,fixture.indexOf(';',table)));
        String ticketNo="WH-"+team.substring(0,8);
        db.db.update("""
                insert into pm_iteration_ticket(ticket_no,title,business_line_code,environment_code,created_by)
                values(?,'订单退款核对差异','A','TEST',?)
                """,ticketNo,lead.user());
        db.db.update("""
                insert into pm_collab_disposition(run_id,finding_key,channel,outcome,ticket_id,recorded_at)
                select ?,'B','TICKET','CREATED',id,? from pm_iteration_ticket where ticket_no=?
                """,report.sourceRef(),cmd.now(),ticketNo);
        when(access.actor(lead.user())).thenReturn(new AgentAccessService.Actor(lead.user(),
                Set.of("agent:view","agent:task:operate","agent:manage","demand:ticket:view")));
        return ticketNo;
    }

    @Test void c07AutoCutoff() throws Exception {
        var first=items.create(lead,request()).id();
        var second=items.create(lead,request()).id();
        var last=items.create(lead,request()).id();
        var art=deliver(first,true);
        String ticket=openTicket(art);
        db.db.update("insert into pm_collab_disposition values(?,'B','INBOX','SENT',null,?)",art.sourceRef(),cmd.now());
        items.act(lead,first,"reviews",review(art,"ACCEPT"));
        deliver(second,true);
        deliver(last,true);
        var cutoff=cmd.now().plusHours(1);
        db.db.update("update pm_collab_item set first_delivered_at=?,line_code='B',env_code='SIM' where id=?",cutoff.plusMinutes(15),last);
        var later=new CollaborationCommands(db,cmd.switches,json,new DataSourceTransactionManager(source),
                Clock.fixed(instant(cutoff.plusMinutes(15)),ZoneOffset.UTC));
        var q=new PatrolQueries(later,new CollaborationAccess(access,agents,later));
        q.reconcileDigests();
        q.reconcileDigests();
        var snapshots=db.db.queryForList("select id from pm_collab_digest where team_id=? order by cutoff_at",String.class,team);
        assertEquals(2,snapshots.size());
        var initial=(PatrolPolicy.Summary)q.digests(lead,snapshots.getFirst()).getFirst().get("summary");
        var latest=(PatrolPolicy.Summary)q.digests(lead,snapshots.getLast()).getFirst().get("summary");
        assertEquals(new PatrolPolicy.Summary(3,2,1,0,List.of(last)),initial);
        assertEquals(new PatrolPolicy.Summary(3,3,1,1,List.of()),latest);
        db.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=? and line_code='B'",cmd.now(),team);
        var scoped=(PatrolPolicy.Summary)q.digests(lead,snapshots.getLast()).getFirst().get("summary");
        assertEquals(new PatrolPolicy.Summary(2,2,1,0,List.of()),scoped);
        assertEquals(1,db.count("select occurrence_count from pm_iteration_ticket where ticket_no=? and status='PENDING_DEV'",ticket));
        assertEquals(1,db.count("select count(*) from pm_collab_disposition where run_id=? and channel='INBOX'",art.sourceRef()));
        assertEquals(1,((List<?>)q.detail(lead,first).get("tickets")).size());
        System.out.println("C07 open ticket occurrences=1 alert=1 after two reconciliations");
        System.out.println("C07 10:00="+initial+" 10:15="+latest+" A-only="+scoped);
    }

    @Test void c11FrozenTicket() {
        var handoff=new TeamHandoff(cmd,acl);
        handoff.items=items;
        var tickets=mock(cn.aslight.workhub.dao.ticket.IterationTicketMapper.class);
        var reports=mock(cn.aslight.workhub.service.agent.AgentReportService.class);
        var declarations=mock(cn.aslight.workhub.service.agent.AgentDeliveryVerificationService.class);
        var bridge=new TicketBridge(cmd,acl,handoff,agents,tickets,reports,declarations);
        var ticket=new cn.aslight.workhub.model.ticket.IterationTicketEntity();
        long number=ThreadLocalRandom.current().nextLong(100000,Long.MAX_VALUE);
        String ref=Long.toString(number);
        ticket.setId(number);
        ticket.setBusinessLineCode("A");
        ticket.setBranchName("feature");
        ticket.setCommitSha("a".repeat(40));
        ticket.setMrUrl("mr1");
        ticket.setTestEnvCode("TEST");
        when(tickets.lockById(number)).thenReturn(ticket);
        String source=items.create(lead,request()).id();
        var dev=makeTeam("DEVELOPMENT");
        var qa=makeTeam("TEST");
        when(access.actor(lead.user())).thenReturn(new AgentAccessService.Actor(lead.user(),
                Set.of("agent:view","agent:task:operate","agent:manage","demand:ticket:view")));
        var expected=new TreeMap<String,TicketEvidence.Delivery>();
        expected.put("r1",new TicketEvidence.Delivery("r1","feature",ticket.getCommitSha(),"mr1",true));
        expected.put("r2",new TicketEvidence.Delivery("r2","feature","b".repeat(40),"mr2",true));
        String baseline=null;
        for(boolean development:List.of(true,false)) {
            var keys=development?List.of("r1","r2"):List.of("A","B");
            var ask=approvedHelp(handoff,source,new TeamHandoff.Request(id(),db.item(source,false).version(),
                    development?dev:qa,"核对",now.plusSeconds(500),keys));
            handoff.decide(lead,ask.id(),new Action(id(),1L,"接手","worker",now.plusSeconds(3600),null,null,"ACCEPT",null));
            String key=db.value("select child_id from pm_collab_assist where id=?",ask.id());
            String rid=id(),cid=id();
            var run=mock(AgentRunEntity.class);
            when(run.id()).thenReturn(rid);
            when(run.agentId()).thenReturn("worker");
            when(run.status()).thenReturn("COMPLETED");
            when(run.conversationId()).thenReturn(cid);
            when(run.createdAt()).thenReturn(cmd.now());
            when(run.specificationJson()).thenReturn(cmd.encode(new AgentRunSpec("synthetic",List.of(scope))));
            when(agents.findRun(rid)).thenReturn(run);
            when(agents.findConversation(cid)).thenReturn(new AgentConversationEntity(cid,"worker","test",null,null,0,
                    lead.user(),1,cmd.now(),cmd.now(),development?"TICKET_DEV":"TICKET_ACCEPT",ref));
            when(reports.read(rid)).thenReturn(json.readTree(cmd.encode(Map.of("reportType",development?"CODE_REVIEW":"GENERAL",
                    "checks",keys.stream().map(k->Map.of("key",k,"outcome","PASS")).toList(),
                    "evidence",keys.stream().map(k->Map.of("targetType","CHECK","targetKey",k,"result","ok")).toList()))));
            if(development) {
                ticket.setDevConversationId(cid);
                var rows=new TreeMap<String,tools.jackson.databind.JsonNode>();
                expected.forEach((k,v)->rows.put(k,json.readTree(cmd.encode(Map.of("projectPath",k,"branch",v.branch(),
                        "declaredCommit",v.sha(),"headCommit",v.sha(),"mrUrl",v.mr(),"status","VERIFIED")))));
                when(declarations.finalDeclarations(rid)).thenReturn(rows);
            } else ticket.setAcceptanceConversationId(cid);
            var bad=new TicketBridge.Link(id(),1L,rid,ref,Map.of("r1",expected.get("r1")),baseline,null,Set.of("A"));
            assertThrows(Rejected.class,()->bridge.link(lead,key,bad));
            var in=new TicketBridge.Link(id(),1L,rid,ref,expected,baseline,null,Set.of("A","B"));
            if (!development) {
                assertThrows(Rejected.class,()->bridge.link(lead,key,in));
                ticket.setAutoAcceptanceEnabled(true);
            }
            assertEquals(bridge.link(lead,key,in),bridge.link(lead,key,in));
            baseline=db.value("select baseline_digest from pm_collab_handoff where item_id=?",key);
            items.act(lead,key,"reviews",review(db.artifact(db.item(key,false).activeArtifactId()),"ACCEPT"));
        }
        assertEquals(2,db.count("select count(*) from pm_collab_handoff where ticket_id=?",ref));
        System.out.println("C11 frozen D r1+r2 Q A+B ticket="+ref+" digest="+baseline);
    }

    Result approvedHelp(TeamHandoff handoff,String source,TeamHandoff.Request req) {
        String sender=db.item(source,false).teamId();
        var gov=new Governance(cmd,acl);
        if(db.count("select count(*) from pm_collab_policy where action_code='ASSIST' and team_id=?",sender)==0)
            gov.publish(lead,new Governance.Rule(id(),0L,sender,scope,"ASSIST",1,now.plusSeconds(3600)));
        var pending=handoff.request(lead,source,req);
        assertEquals("PENDING",pending.status());
        assertEquals(0,db.count("select count(*) from pm_collab_assist where id=?",pending.id()));
        var digest=db.value("select frozen_hash from pm_collab_approval where id=?",pending.id());
        String approver=db.count("select count(*) from pm_collab_grant_scope where team_id=? and subject_id='孟宁'",sender)>0?"孟宁":"alpha";
        gov.decide(Subject.human(approver),pending.id(),new Governance.Decision(id(),1L,"APPROVE","同意共享最小范围",digest));
        var approved=handoff.request(lead,source,new TeamHandoff.Request(id(),req.expectedVersion(),req.teamId(),
                req.summary(),req.expiresAt(),req.requirements()));
        assertEquals("CONSUMED",db.value("select status from pm_collab_approval where id=?",pending.id()));
        return approved;
    }

    Result approvedRemote(PeerRegistry registry,String key,String op,PeerRegistry.Remote body) {
        var gov=new Governance(cmd,acl);
        if(db.count("select count(*) from pm_collab_policy where action_code='REMOTE' and team_id=?",team)==0) {
            assertThrows(Rejected.class,()->gov.publish(lead,new Governance.Rule(id(),0L,team,scope,"REMOTE",1,now.plusSeconds(3600))));
            gov.publish(lead,new Governance.Rule(id(),0L,team,scope,"REMOTE",2,now.plusSeconds(3600)));
            db.db.update("insert into pm_collab_quota(team_id,period_key,pool,max_runs,max_seconds) values(?,'2026-12','NORMAL',2,30)",team);
        }
        var pending=registry.remote(lead,key,op,body);
        assertEquals("PENDING",pending.status());
        var digest=db.value("select frozen_hash from pm_collab_approval where id=?",pending.id());
        gov.decide(Subject.human("alpha"),pending.id(),new Governance.Decision(id(),1L,"APPROVE","business",digest));
        gov.decide(Subject.human("beta"),pending.id(),new Governance.Decision(id(),2L,"APPROVE","governance",digest));
        var next=new PeerRegistry.Remote(id(),body.expectedVersion(),body.peerId(),body.taskId(),body.input(),pending.id());
        var result=registry.remote(lead,key,op,next);
        assertEquals("CONSUMED",db.value("select status from pm_collab_approval where id=?",pending.id()));
        System.out.println("C17 L2 consumed for "+op+" approval="+pending.id()+" status="+result.status());
        return result;
    }
    @Test @Timeout(100) void tenantTls() throws Exception {
        var dir=java.nio.file.Files.createTempDirectory("loopback");
        var cert=dir.resolve("cert.pem");
        var privateFile=dir.resolve("private.pem");
        var mode=dir.resolve("mode");
        var received=dir.resolve("count");
        java.nio.file.Files.writeString(mode,"");
        var generate=new ProcessBuilder("openssl","req","-x509","-nodes","-newkey","rsa:2048","-days","1",
                "-subj","/CN=127.0.0.1","-addext","subjectAltName=IP:127.0.0.1","-keyout",privateFile.toString(),"-out",cert.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        assertEquals(0,generate.waitFor());
        var trust=java.security.KeyStore.getInstance("PKCS12");
        trust.load(null,null);
        try(var input=java.nio.file.Files.newInputStream(cert)) {
            trust.setCertificateEntry("local",java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(input));
        }
        var tm=javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tm.init(trust);
        var context=javax.net.ssl.SSLContext.getInstance("TLS");
        context.init(null,tm.getTrustManagers(),null);
        String secret=id();
        var config=Map.of("out",secret,"tenant","north","role","server","key",privateFile.toString(),
                "cert",cert.toString(),"mode",mode.toString(),"received",received.toString());
        var child=launch(config);
        var replacement=launch(config);
        try {
            var registry=new PeerRegistry(cmd,acl);
            class Local implements PeerRegistry.Binding {
                String tenant="north",identity="synthetic";
                String flow="BOTH";
                public String direction(){return flow;}
                java.net.URI address;
                Instant expires=now.plusSeconds(600);
                public String alias(){return "local-"+team;}
                public String teamId(){return team;}
                public String principal(){return identity;}
                public String tenant(){return tenant;}
                public int callbackPort(){return address.getPort();}
                public String token(){return secret;}
                public java.net.URI endpoint(){return address;}
                public Instant validUntil(){return expires;}
                public javax.net.ssl.SSLContext tls(){return context;}
            }
            var binding=new Local();
            binding.address=java.net.URI.create(peerLine(child));
            registry.bindings=List.of(binding);
            String ref=binding.alias();
            String key=registry.save(lead,null,new PeerRegistry.Change(id(),null,team,ref,false)).id();
            var probe=new EvidenceProtocol(cmd,key,team,binding.principal(),binding.address,"north",context);
            for(String change:List.of("version","address","tenant","skill")) {
                java.nio.file.Files.writeString(mode,change);
                assertThrows(Rejected.class,()->registry.verify(lead,key,new PeerRegistry.Change(id(),1L,team,ref,false)));
            }
            java.nio.file.Files.writeString(mode,"");
            var failedCard=registry.list(lead).stream().filter(r->key.equals(r.get("id"))).findFirst().orElseThrow();
            assertEquals(4,((List<?>)failedCard.get("inspections")).size());
            assertTrue(cmd.encode(failedCard).contains("技能范围不符"));
            binding.tenant="other";
            assertThrows(Rejected.class,()->registry.verify(lead,key,new PeerRegistry.Change(id(),1L,team,ref,false)));
            binding.tenant="north";
            binding.identity="other";
            assertThrows(Rejected.class,()->registry.verify(lead,key,new PeerRegistry.Change(id(),1L,team,ref,false)));
            assertTrue(cmd.encode(registry.list(lead)).contains("身份或认证不符"));
            binding.identity="synthetic";
            binding.expires=now;
            assertThrows(Rejected.class,()->registry.verify(lead,key,new PeerRegistry.Change(id(),1L,team,ref,false)));
            binding.expires=now.plusSeconds(600);
            registry.verify(lead,key,new PeerRegistry.Change(id(),1L,team,ref,false));
            registry.save(lead,key,new PeerRegistry.Change(id(),2L,team,ref,true));
            String item=items.create(lead,request()).id();
            var wrong=new EvidenceProtocol(cmd,key,team,binding.principal(),binding.address,"south",context);
            var payload=new EvidenceProtocol.Input("check-evidence","demo-1",List.of("A"),List.of("A"));
            assertThrows(Rejected.class,()->wrong.send(item,payload,null,secret));
            assertFalse(java.nio.file.Files.exists(received));
            System.out.println("C12 TLS pid="+child.pid()+" skill/address/version/tenant/principal/expiry rejected, unauthorized business posts=0");
            assertEquals(413,assertThrows(Rejected.class,()->probe.inbound("local",item,"POST","/message:send",new byte[1048577])).status);
            var task=probe.send(item,payload,null,secret);
            assertEquals("COMPLETED",task.state());
            assertThrows(java.io.IOException.class,()->probe.subscribe(task.taskId(),id(),31000,id(),secret));
            assertEquals(task,probe.poll(task.taskId(),secret,false));
            assertEquals(1,java.nio.file.Files.readAllLines(received).size());
            java.nio.file.Files.writeString(mode,"conflict");
            for(int retry=0;retry<2;retry++)
                assertEquals(409,assertThrows(Rejected.class,()->probe.poll(task.taskId(),secret,false)).status);
            assertEquals(1,db.count("select count(*) from pm_collab_audit where item_id=? and action_code='TERMINAL_CONFLICT' and outcome='MANUAL'",item));
            assertEquals(1,db.count("select count(*) from pm_collab_outbox where item_id=? and event_type='REMOTE_CONFLICT'",item));
            java.nio.file.Files.writeString(mode,"");
            assertEquals(task,probe.poll(task.taskId(),secret,false));
            System.out.println("C15 TLS conflicting terminal twice, manual audit=1 event=1 original result retained");
            db.db.update("""
                    insert into pm_collab_grant_scope(team_id,revision,subject_type,subject_id,line_code,env_code,action_code,valid_until)
                    values(?,1,'USER',?,'A','TEST','REMOTE',?)
                    """,team,lead.user(),cmd.now().plusDays(1));
            var work=items.create(lead,new NewItem(id(),null,team,"REMOTE_CHECK",scope,request().window(),
                    "worker","reviewer","回执补偿",List.of("A"),"NORMAL",request().dueAt()));
            var awaiting=approvedRemote(registry,work.id(),"remote-attempts",new PeerRegistry.Remote(id(),1L,key,null,
                    new EvidenceProtocol.Input("check-evidence","demo-8",List.of("A"),List.of()),null));
            assertEquals("INPUT_REQUIRED",awaiting.status());
            assertEquals(1,db.count("select count(*) from pm_collab_audit where item_id=? and outcome='POLL_ONLY'",work.id()));
            java.nio.file.Files.writeString(mode,"finished");
            var watcher=new PeerCallbacks(cmd,registry);
            db.db.update("update pm_collab_watch set next_at=? where attempt_id=?",cmd.now(),awaiting.id());
            watcher.sweep();
            assertEquals("SUCCEEDED",db.attempt(awaiting.id(),false).status());
            assertEquals("DONE",db.value("select status from pm_collab_watch where attempt_id=?",awaiting.id()));
            db.db.update("update pm_collab_watch set next_at=? where attempt_id=?",cmd.now(),awaiting.id());
            watcher.sweep();
            assertEquals(1,db.count("select count(*) from pm_collab_artifact where item_id=?",work.id()));
            assertEquals(1,db.count("select count(*) from pm_collab_watch where attempt_id=? and status='DONE'",awaiting.id()));
            assertEquals(2,java.nio.file.Files.readAllLines(received).size());
            System.out.println("C15 TLS rejected 501, scheduler sweep recovered terminal without push, one artifact and no duplicate send");
            java.nio.file.Files.writeString(mode,"large");
            assertThrows(java.io.IOException.class,()->probe.inspect(secret));
            java.nio.file.Files.writeString(mode,"delay");
            assertThrows(java.net.http.HttpTimeoutException.class,()->probe.inspect(secret));
            java.nio.file.Files.writeString(mode,"fail");
            for(int i=0;i<3;i++) assertThrows(java.io.IOException.class,()->probe.inspect(secret));
            assertEquals(1,db.count("select count(*) from pm_collab_peer where id=? and failures=5 and enabled=false",key));
            assertThrows(Rejected.class,()->probe.send(item,payload,task.taskId(),secret));
            java.nio.file.Files.writeString(mode,"revised");
            binding.flow="IN";
            binding.address=java.net.URI.create(peerLine(replacement));
            assertEquals("REVIEW_REQUIRED",registry.verify(lead,key,new PeerRegistry.Change(id(),4L,team,ref,false)).status());
            assertThrows(Rejected.class,()->registry.save(lead,key,new PeerRegistry.Change(id(),5L,team,ref,true)));
            var review=registry.list(Subject.human("beta")).stream().filter(r->key.equals(r.get("id"))).findFirst().orElseThrow();
            assertEquals(true,review.get("canRestore"));
            assertEquals(7,((List<?>)review.get("differences")).size());
            assertTrue(cmd.encode(review).contains("新受信地址"));
            assertTrue(cmd.encode(review).contains("仅接收"));
            assertFalse(cmd.encode(review).contains(binding.address.toString()));
            assertFalse(cmd.encode(review).contains(secret));
            System.out.println("R5 peer 7 fields and historical mismatches, no address or credential in response");
            registry.save(Subject.human("beta"),key,new PeerRegistry.Change(id(),5L,team,ref,true));
            assertThrows(Rejected.class,()->new EvidenceProtocol(cmd,key,team,binding.principal(),binding.address,"north",context).send(item,payload,null,secret));
            assertEquals("IN",db.value("select flow_mode from pm_collab_peer where id=?",key));
            assertEquals(1,db.count("select count(*) from pm_collab_peer where id=? and failures=0 and enabled=true and endpoint=?",key,binding.address.toString()));
            assertThrows(Rejected.class,()->probe.poll(task.taskId(),secret,false));
            System.out.println("C12 C15 TLS send=1 rejected push poll completed, 1MiB+ rejected both ways, 15s timeout, fifth failure paused, separate admin restored");
            var ready=new CountDownLatch(5);
            var finish=new CountDownLatch(1);
            try(var pool=Executors.newFixedThreadPool(5)) {
                for(int n=0;n<5;n++) pool.submit(()->new PeerTraffic(cmd,key).call(false,()->{
                    ready.countDown();finish.await(5,TimeUnit.SECONDS);return 1;
                }));
                assertTrue(ready.await(5,TimeUnit.SECONDS));
                assertEquals(429,assertThrows(Rejected.class,()->new PeerTraffic(cmd,key).call(false,()->0)).status);
                finish.countDown();
            }
            Thread.sleep(1050);
            long begin=System.nanoTime();
            for(int n=0;n<11;n++) new PeerTraffic(cmd,key).call(false,()->1);
            long millis=(System.nanoTime()-begin)/1000000;
            assertTrue(millis>=990);
            System.out.println("C12 shared connection 6th=429, 11 permits in ms="+millis);
        } finally {
            child.destroyForcibly();replacement.destroyForcibly();
            java.nio.file.Files.deleteIfExists(privateFile);
        }
    }
    @Test void recoveryAndFrozenGovernance() throws Exception {
        String key=items.create(lead,request()).id();
        items.act(lead,key,"reviews",review(deliver(key,true),"ACCEPT"));
        var t=db.team(team,false);
        var rules=teams.list(lead,1,100,true).items().stream().filter(row->team.equals(row.get("id"))).findFirst().orElseThrow().get("grants");
        var grants=Arrays.asList(json.readValue(cmd.encode(rules),Grant[].class));
        var before=new TeamInput(id(),1L,t.name(),t.kind(),t.leaderAgentId(),t.takeoverUser(),instant(t.validUntil()),false,false,null,grants);
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var change=pool.submit(()->cmd.transaction(()->{
                var result=teams.save(lead,team,before);
                entered.countDown();
                try { release.await(5,TimeUnit.SECONDS); } catch(InterruptedException ex){throw new IllegalStateException(ex);}
                return result;
            }));
            assertTrue(entered.await(10,TimeUnit.SECONDS));
            var writer=pool.submit(()->assertThrows(Rejected.class,()->items.create(lead,request())));
            try {Thread.sleep(100);assertFalse(writer.isDone());} finally {release.countDown();}
            assertEquals("DISABLED",change.get().status());
            writer.get();
        }
        assertThrows(Rejected.class,()->queries.detail(lead,key));
        var next=new TeamInput(id(),2L,t.name(),t.kind(),t.leaderAgentId(),t.takeoverUser(),instant(t.validUntil()),true,false,null,grants);
        var restore=teams.save(lead,team,next);
        assertEquals("PENDING",restore.status());
        assertThrows(Rejected.class,()->queries.detail(lead,key));
        var changes=new OrganizationChanges(cmd,acl);
        var approver=Subject.human("beta");
        var digest=changes.list(approver,team).getFirst().get("digest").toString();
        var vote=new OrganizationChanges.Vote(id(),1L,digest,"复核恢复范围",true);
        assertThrows(Rejected.class,()->changes.vote(Subject.human("alpha"),restore.id(),vote));
        assertEquals("APPLIED",changes.vote(approver,restore.id(),vote).status());
        assertEquals(key,queries.detail(lead,key).get("id"));
        assertEquals(1,db.count("select count(*) from pm_collab_item where team_id=?",team));
        System.out.println("C16 C17 concurrent disable rejected queued creation, stale detail denied, separate governance actor restored v3");
    }

    @Test void monthBoundaryAndAudit() {
        var ledger=new QuotaLedger(cmd,acl);
        var a=items.create(lead,request()).attemptId();
        db.db.update("insert into pm_collab_quota(team_id,period_key,pool,max_runs,max_seconds) values(?,'2026-12','NORMAL',2,120),(?,'2027-01','NORMAL',2,120)",team,team);
        ledger.reserve(a,ZoneOffset.UTC,60);
        var future=new CollaborationCommands(db,cmd.switches,json,new DataSourceTransactionManager(source),
                Clock.fixed(Instant.parse("2027-01-01T00:01:00Z"),ZoneOffset.UTC));
        var later=new QuotaLedger(future,acl);
        later.settle(a,true,42L,null);
        later.settle(a,true,42L,null);
        assertEquals(42,db.count("select used_seconds from pm_collab_quota where team_id=? and period_key='2026-12'",team));
        assertEquals(0,db.count("select used_seconds from pm_collab_quota where team_id=? and period_key='2027-01'",team));
        String first=items.create(lead,request()).id();
        items.act(lead,first,"reviews",review(deliver(first,true),"ACCEPT"));
        var auditor="audit-"+id();
        for(String action:List.of("AUDIT","EXPORT")) db.db.update("""
            insert into pm_collab_grant_scope values(?,1,'USER',?,'A','TEST',?,?,null)
            """,team,auditor,action,cmd.now().plusDays(1));
        team=makeTeam("INSPECTION");
        String otherItem=items.create(lead,request()).id();
        items.act(lead,otherItem,"reviews",review(deliver(otherItem,true),"ACCEPT"));
        var report=new CollaborationAudit(cmd,acl);
        String csv=report.csv(Subject.human(auditor),false);
        assertTrue(csv.contains(first));
        assertFalse(csv.contains(otherItem) || csv.contains(lead.user()) || csv.contains("需核实"));
        db.db.update("update pm_collab_grant_scope set revoked_at=? where subject_id=? and action_code='EXPORT'",cmd.now(),auditor);
        assertThrows(Rejected.class,()->report.csv(Subject.human(auditor),false));
        System.out.println("C18 C19 cross-month settlement 42/0, audit excludes other team, actor and evidence, export revoked");
    }


    @Test void approvalStepsDoNotPageOrReplaceApprovalTotals() {
        var key=items.create(lead,request()).id();
        db.db.update("""
            insert into pm_collab_grant_scope
            select team_id,revision,subject_type,subject_id,line_code,env_code,'APPROVE',valid_until,revoked_at
            from pm_collab_grant_scope where team_id=? and subject_id=? and action_code='VIEW'
            """,team,lead.user());
        db.db.update("""
            insert into pm_collab_approval(id,team_id,item_id,item_version,policy_version,action_code,
                frozen_hash,expires_at,status,levels,version,created_by,created_at,updated_at)
            with recursive seq(n) as (select 1 union all select n+1 from seq where n<103)
            select uuid(),?,?,1,1,'ASSIST',sha2(n,256),?,'APPROVED',2,3,'林君',?,? from seq
            """,team,key,cmd.now().plusHours(2),cmd.now(),cmd.now());
        for(int n:List.of(1,2)) db.db.update("""
            insert into pm_collab_approval_step select id,?,?,'APPROVE','已复核',?
            from pm_collab_approval where team_id=?
            """,n,"复核员"+n,cmd.now(),team);
        var gov=new Governance(cmd,acl);
        var seen=new HashSet<Object>();
        for(int page:List.of(1,2)) {
            var batch=PortalWindow.read(page,100,window->gov.approvals(lead,window));
            assertEquals(103,batch.total());
            assertEquals(page==1?100:3,batch.items().size());
            for(var row:batch.items()) {
                assertEquals(2,((List<?>)row.get("steps")).size());
                assertTrue(seen.add(row.get("id")));
                assertNull(row.get("reason"));
            }
        }
        db.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=? and action_code='APPROVE'",cmd.now(),team);
        assertEquals(0,PortalWindow.read(1,20,window->gov.approvals(lead,window)).total());
    }

    @Test void portalBoundaries() {
        var key=items.create(lead,request()).id();
        db.db.update("update pm_collab_item set original_due_at=? where id=?",cmd.now(),key);
        var digest=queries.digest(lead,new DigestInput(id(),null,team,now,"分页基准"));
        var otherKey=items.create(lead,new NewItem(id(),null,team,"SPECIAL_INSPECTION",other,request().window(),
                executorAlias,reviewerAlias,"乙线隔离",List.of("A"),"NORMAL",now.plusSeconds(300))).id();
        db.db.update("""
            insert into pm_collab_digest(id,team_id,cutoff_at,version,content_hash,snapshot,reason,created_by,created_at)
            with recursive seq(n) as (select 2 union all select n+1 from seq where n<103)
            select uuid(),team_id,cutoff_at,n,sha2(concat(id,n),256),snapshot,reason,created_by,created_at
            from pm_collab_digest cross join seq where id=?
            """,digest.id());
        var controller=new cn.aslight.workhub.controller.agent.CollaborationController(teams,new PatrolPlans(cmd,acl,items),items,queries);
        var auth=new org.springframework.security.authentication.TestingAuthenticationToken(lead.user(),null,"agent:view");
        var connections=new java.util.concurrent.atomic.AtomicInteger();
        db.db.setDataSource(new DelegatingDataSource(source) {
            @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
                connections.incrementAndGet();
                return super.getConnection();
            }
        });
        try {
            var first=(Page<?>)controller.digests(auth,1,100).data();
            int count=connections.getAndSet(0);
            var last=(Page<?>)controller.digests(auth,2,100).data();
            assertEquals(count,connections.get());
            assertTrue(count<=3,"批量查询数 "+count);
            assertEquals(103,first.total());
            assertEquals(100,first.items().size());
            assertEquals(3,last.items().size());
            var ids=java.util.stream.Stream.concat(first.items().stream(),last.items().stream())
                    .map(row->((Map<?,?>)row).get("id").toString()).toList();
            assertEquals(103,new HashSet<>(ids).size());
            for(var row:java.util.stream.Stream.concat(first.items().stream(),last.items().stream()).toList()) {
                var data=(Map<?,?>)row;
                long version=((Number)data.get("version")).longValue();
                if(version==1) assertNull(data.get("prior"));
                else assertEquals(version-1,((Map<?,?>)data.get("prior")).get("version"));
            }
            assertEquals(ids.stream().sorted(Comparator.reverseOrder()).toList(),ids);
            assertEquals(20,((Page<?>)controller.digests(auth,1,20).data()).items().size());
            assertThrows(Rejected.class,()->controller.digests(auth,1,101));
            System.out.println("R5 103 digests sorted unique pages=100+3 default=20 size101 rejected JDBC reads/page="+count);
        } finally {db.db.setDataSource(source);}
        var preview=teams.preview(lead,team);
        assertEquals(2,preview.get("pending"));
        var first=queries.list(lead,team,null,1,20);
        assertTrue(first.items().stream().allMatch(x->List.of("escalations").equals(x.get("allowedActions"))));
        items.act(lead,key,"escalations",new Action(id(),1L,"人工核对",null,null,null,null,null,null));
        assertEquals(409,assertThrows(Rejected.class,()->items.act(lead,key,"escalations",
                new Action(id(),1L,"过期",null,null,null,null,null,null))).status);
        assertEquals(List.of("takeover"),queries.list(lead,team,"ESCALATED",1,20).items().getFirst().get("allowedActions"));
        var teamRow=teams.list(lead,1,100,true).items().getFirst();
        var grants=Arrays.asList(json.readValue(cmd.encode(teamRow.get("grants")),Grant[].class));
        var disable=new TeamInput(id(),1L,"合成团队-"+team,"INSPECTION",reviewerAlias,lead.user(),now.plusSeconds(172800),false,false,null,grants);
        assertEquals(409,assertThrows(Rejected.class,()->teams.save(lead,team,disable,(String)preview.get("impactKey"))).status);
        db.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=? and subject_id=? and line_code='A'",cmd.now(),team,lead.user());
        assertEquals(1,teams.preview(lead,team).get("pending"));
        assertEquals(0,((Page<?>)controller.digests(auth,2,100).data()).total());
        assertEquals(otherKey,queries.list(lead,team,null,1,20).items().getFirst().get("id"));
        assertThrows(Rejected.class,()->items.act(lead,key,"takeover",new Action(id(),2L,"撤权",null,null,null,null,null,null)));
        teams.save(lead,team,disable,(String)teams.preview(lead,team).get("impactKey"));
        assertFalse(db.team(team,false).enabled());
        System.out.println("R5 permissions: preview pending 2 -> 1; revoked page total 103 -> 0; stale item/preview 409; disabled");
    }

    @Test void planImpact() {
        executorAlias="巡检员-"+id();
        team=makeTeam("INSPECTION");
        var plans=new PatrolPlans(cmd,acl,items);
        var saved=plans.save(lead,null,new PlanInput(id(),null,team,executorAlias,scope,List.of("A"),"Asia/Shanghai",60,true,now,1L));
        var preview=plans.preview(lead,saved.id());
        assertTrue(((Number)preview.get("future_window")).longValue()>0);
        var body=new PlanInput(id(),1L,team,executorAlias,scope,List.of("A"),"Asia/Shanghai",60,false,now,1L);
        assertThrows(Rejected.class,()->plans.save(lead,saved.id(),body,""));
        plans.save(lead,saved.id(),body,(String)preview.get("impactKey"));
        assertEquals(0,plans.preview(lead,saved.id()).get("pending"));
        assertThrows(Rejected.class,()->plans.preview(Subject.human("alpha"),saved.id()));
        System.out.println("R5 plan windows before="+preview.get("future_window")+" after=0; missing preview and unauthorized rejected");
    }
}
