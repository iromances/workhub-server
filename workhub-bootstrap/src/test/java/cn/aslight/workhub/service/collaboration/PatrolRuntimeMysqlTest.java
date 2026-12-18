package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.dao.agent.*;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.ticket.*;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.ticket.*;
import cn.aslight.workhub.service.ticket.*;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.service.agent.*;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiGatewayResult;
import cn.aslight.workhub.service.mcp.McpResourceService;
import cn.aslight.workhub.service.mcp.McpRuntimeService;
import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅供隔离兼容库，先载入 src/test/runtime319.sql 及《协作工具与恢复》列出的协作增量。无模型连接。 */
@EnabledIfEnvironmentVariable(named="WH319_RUNTIME",matches="isolated")
class PatrolRuntimeMysqlTest {
    final DriverManagerDataSource source=new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:33319/wh319_runtime?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC",
            "synthetic319",System.getenv("WH319_DB_PASSWORD"));
    final ObjectMapper json=new ObjectMapper();
    final CollaborationStore db=new CollaborationStore(new JdbcTemplate(source));
    CollaborationCommands cmd=new CollaborationCommands(db,new CollaborationSwitches(true,true,true,false,false),
            json,new DataSourceTransactionManager(source));
    final Subject actor=Subject.human(id());
    final AgentScope scope=new AgentScope("A","TEST");
    AgentMapper mapper;
    IterationTicketService tickets;
    IterationTicketMapper ticketMapper;
    AgentTurnHooks hooks;
    NotificationService notifications;
    IterationTicketAutomationService automation;
    AgentDeliveryVerificationService declarations;
    CollaborationTeams teams;
    AgentReportService reports;
    PatrolEvidence evidence;
    PatrolExecution execution;
    AgentWorkbenchService workbench;
    AgentRunStore store;
    PatrolItems items;
    AgentConversationService turns;
    PatrolQueries queries;
    CollaborationAccess acl;
    String team,worker=id(),reviewer=id();
    Instant end=instant(cmd.now()),start=end.minusSeconds(3600);

    @BeforeEach void setup(TestInfo info) {
        if (info!=null && info.getTestMethod().orElseThrow().getName().startsWith("governed"))
            cmd=new CollaborationCommands(db,new CollaborationSwitches(true,true,true,false,true),json,new DataSourceTransactionManager(source));
        var config=new org.apache.ibatis.session.Configuration(new org.apache.ibatis.mapping.Environment("isolated",
                new org.mybatis.spring.transaction.SpringManagedTransactionFactory(),source));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(AgentMapper.class);
        config.addMapper(IterationTicketMapper.class);
        config.addMapper(IterationTicketLogMapper.class);
        config.addMapper(AgentReportMapper.class);
        var session=new org.mybatis.spring.SqlSessionTemplate(new org.apache.ibatis.session.SqlSessionFactoryBuilder().build(config));
        mapper=session.getMapper(AgentMapper.class);
        var access=spy(new AgentAccessService(null,null,mapper,json));
        doAnswer(call->new AgentAccessService.Actor(call.getArgument(0),
                Set.of("agent:view","agent:task:operate","agent:manage","demand:ticket:view"))).when(access).actor(anyString());
        doNothing().when(access).validateScopes(anyList());
        var providers=mock(AiProviderConfigService.class);
        var provider=new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setVersion(1);
        provider.setChannelType("API");
        provider.setApiProtocol("synthetic");
        when(providers.getEnabledById(1L)).thenReturn(provider);
        if(info!=null) for(var employee:List.of(worker,reviewer)) {
            var cfg=new AgentConfiguration(employee,"synthetic",1L,"synthetic",List.of(scope,new AgentScope("B","SIM")),2,60,1,"P1",List.of("INBOX"));
            mapper.insertAgent(new AgentDefinitionEntity(employee,employee,cmd.encode(cfg),true,
                    employee.equals(worker)?"synthetic-worker":"synthetic-review",1,cmd.now(),cmd.now()));
        }
        acl=new CollaborationAccess(access,mapper,cmd);
        evidence=new PatrolEvidence(cmd,acl);
        workbench=new AgentWorkbenchService(mapper,access,providers,null,json);
        reports=new AgentReportService(session.getMapper(AgentReportMapper.class),json);
        turns=new AgentConversationService(mapper,access,workbench,reports,mock(AgentMonitorRunMapper.class),json);
        for(Object target:List.of(workbench,turns,reports)) ReflectionTestUtils.setField(target,"patrolEvidence",evidence);
        ReflectionTestUtils.setField(access,"patrol",evidence);
        store=new AgentRunStore(mapper,json,access,new AgentToolData(json),providers,null);
        var lines=mock(BusinessLineMapper.class);
        var line=new BusinessLineEntity();
        line.setBusinessLineCode("A");
        line.setBusinessLineName("合成甲线");
        line.setSupportedEnvironments("TEST");
        line.setEnabled(true);
        when(lines.findByCode("A")).thenReturn(line);
        when(lines.findAll(null)).thenReturn(List.of(line));
        var users=mock(UserMapper.class);
        when(users.findBusinessLineMembers("A")).thenReturn(List.of(new UserOptionResponse("receiver","合成接收人","A")));
        notifications=mock(NotificationService.class);
        var notifier=new AgentRunNotifier(mapper,reports,users,notifications,null,null,json);
        ticketMapper=session.getMapper(IterationTicketMapper.class);
        var settings=mock(cn.aslight.workhub.service.system.SysConfigService.class);
        declarations=new AgentDeliveryVerificationService(mapper,store,access,lines,settings,null,json,cmd.tx);
        automation=new IterationTicketAutomationService(ticketMapper,session.getMapper(IterationTicketLogMapper.class),
                mapper,workbench,turns,declarations,lines,settings,null,null,null,null,notifications,json);
        tickets=new IterationTicketService(ticketMapper,session.getMapper(IterationTicketLogMapper.class),lines,null,users,
                mapper,session.getMapper(AgentReportMapper.class),reports,null,null,null,automation,notifications,json);
        hooks=new AgentTurnHooks(mapper,reports,notifier,tickets,automation);
        for(Object target:List.of(tickets,notifier,hooks)) ReflectionTestUtils.setField(target,"patrolEvidence",evidence);
        for(Object target:List.of(tickets,automation)) ReflectionTestUtils.setField(target,"baselineGuard",new TicketBaselineGuard(cmd));
        teams=new CollaborationTeams(cmd,acl);
        var grants=List.of(new Grant("USER",actor.user(),scope,List.of("VIEW","ASSIGN","MANAGE","REVIEW","TAKEOVER","ASSIST","GOVERN","SAMPLE","AUDIT","EXPORT"),null),
                new Grant("AGENT",worker,scope,List.of("WORK"),null),
                new Grant("AGENT",reviewer,scope,List.of("VIEW","REVIEW"),null));
        if(info!=null) team=teams.save(actor,null,new TeamInput(id(),null,id(),"INSPECTION",reviewer,actor.user(),
                end.plusSeconds(172800),true,true,null,grants)).id();
        items=new PatrolItems(cmd,acl);
        queries=new PatrolQueries(cmd,acl);
        execution=new PatrolExecution(cmd,acl,mapper,turns,reports,new PatrolPlans(cmd,acl,items),evidence);
        execution.tools=new CollaborationTools(mapper,cmd,acl,teams,items,queries,null,new CollaborationInbox(cmd,acl),evidence);
        ReflectionTestUtils.setField(execution,"queries",queries);
        if(cmd.switches.governance()) {
            var ledger=new QuotaLedger(cmd,acl);
            ReflectionTestUtils.setField(execution,"quota",ledger);
            ReflectionTestUtils.setField(evidence,"quota",ledger);
        }
        ReflectionTestUtils.setField(execution,"inbox",new CollaborationInbox(cmd,acl));
    }

    String report(boolean complete) throws Exception {
        var doc=(ObjectNode)json.readTree(Files.readString(Path.of("../workhub-service/src/test/resources/agent/report-v2.json")));
        var r=(ObjectNode)doc.path("report");
        var range=(ObjectNode)r.path("scope");
        range.putArray("businessLines").add("A");
        ((ObjectNode)range.path("window")).put("from",start.toString()).put("to",end.toString());
        ((ObjectNode)r.path("evidence").path(0)).put("locator",team);
        ((ObjectNode)r.path("findings").path(0)).put("signature",team);
        if (complete) {
            var proof=((ObjectNode)r.path("evidence").path(0)).deepCopy();
            proof.put("key","proof").put("targetType","CHECK").put("targetKey","checks-1");
            ((tools.jackson.databind.node.ArrayNode)r.path("evidence")).add(proof);
        }
        return cmd.encode(doc);
    }

    AgentRunEntity cycle(boolean review,String answer) {
        execution.tick();
        execution.tick();
        var run=cmd.transaction(store::claim);
        assertNotNull(run);
        assertEquals(review?reviewer:worker,run.agentId());
        assertEquals(List.of(scope),store.context(run).spec().scopes());
        assertEquals(List.of(scope),store.context(run).configuration().scopes());
        assertTrue(execution.start(run));
        store.requireActive(run.id(),run.ownerToken());
        assertEquals(review,execution.tools.visible(run.toolToken()).contains("review_collaboration_artifact"));
        execution.submit(run,run.ownerToken(),answer);
        cmd.transaction(()->{store.finishChat(run.id(),run.ownerToken(),answer,null,null,null);return null;});
        assertTrue(execution.tools.visible(run.toolToken()).isEmpty());
        var done=mapper.findRun(run.id());
        cmd.transaction(()->{hooks.afterTurn(done.id());hooks.afterTurn(done.id());return null;});
        assertTrue(db.forRun(done.id()).terminal());
        assertEquals(review?0:1,reports.count(run.id()));
        System.out.println("runtime attempt="+db.forRun(run.id()).id()+" run="+run.id()+" review="+review+" state="+done.status());
        return done;
    }

    @Test void crossWindowFacts() throws Exception {
        db.db.update("update pm_collab_team set auto_review=false where id=?",team);
        for(int round=0;round<5;round++) {
            var key=items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                    worker,reviewer,"订单对账巡检",List.of("checks-1"),"NORMAL",cmd.now().toInstant(ZoneOffset.UTC).plusSeconds(3600))).id();
            var doc=(ObjectNode)json.readTree(report(true));
            var report=(ObjectNode)doc.path("report");
            var finding=(ObjectNode)report.path("findings").path(0);
            finding.put("severity",round==2?"P2":"P0");
            if(round>=2) ((ObjectNode)report.path("evidence").path(0)).put("locator",id());
            if(round==3) finding.put("disposition","RESOLVED");
            if(round==4) ((ObjectNode)report.path("scope")).putArray("businessLines").add("B");
            var run=cycle(false,cmd.encode(doc));
            assertEquals(round==0,db.count("select count(*) from pm_collab_disposition where run_id=? and channel='INBOX'",run.id())==1);
            assertEquals(round==0 || round==2,db.count("select count(*) from pm_collab_disposition where run_id=? and channel='TICKET'",run.id())==1);
            assertEquals(round<2?1:2,ticketMapper.findLatestBySignature("A",team).getOccurrenceCount());
            if(round==1) assertEquals("REFERENCE",db.value("select relation_type from pm_collab_finding_link where run_id=?",run.id()));
            if(round==4) {
                assertEquals("QUARANTINED",db.forRun(run.id()).status());
                assertTrue(queries.artifacts(actor,key).isEmpty());
            } else accept(key);
            System.out.println("C03 C05 window="+round+" run="+run.id()+" "+db.forRun(run.id()).status()+" occurrences="+ticketMapper.findLatestBySignature("A",team).getOccurrenceCount());
            start=start.minusSeconds(3600);
            end=end.minusSeconds(3600);
        }
    }

    @Test void deleteFrozenEmployee() throws Exception {
        var key=items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                worker,reviewer,"冻结核对",List.of("checks-1"),"NORMAL",end.plusSeconds(3600))).id();
        Runnable delete=()->cmd.transaction(()->{workbench.deleteAgent(worker,mapper.findAgent(worker).version(),actor.user());return null;});
        assertThrows(Rejected.class,delete::run);
        cycle(false,report(true));
        cycle(true,cmd.encode(Map.of("decision","ACCEPT","reason","核对完整")));
        db.db.update("update pm_agent_definition set enabled=false where id=?",worker);
        var lock=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var freeze=pool.submit(()->cmd.transaction(()->{
                items.hold(actor,key,new Action(id(),db.item(key,false).version(),"争议保留",null,null,null,null,"FREEZE",null));
                lock.countDown();
                try { release.await(5,java.util.concurrent.TimeUnit.SECONDS); } catch(InterruptedException ex){throw new IllegalStateException(ex);}
                return null;
            }));
            assertTrue(lock.await(5,java.util.concurrent.TimeUnit.SECONDS));
            var blocked=pool.submit(()->assertThrows(Rejected.class,delete::run));
            try { Thread.sleep(100);assertFalse(blocked.isDone()); } finally { release.countDown(); }
            freeze.get();blocked.get();
        }
        items.hold(actor,key,new Action(id(),db.item(key,false).version(),"争议解除",null,null,null,null,"RELEASE",null));
        delete.run();
        assertNull(mapper.findAgent(worker));
        assertEquals(1,queries.artifacts(actor,key).size());
        System.out.println("C08 employee deletion blocked by concurrent hold, released and deleted, snapshot retained "+key);
    }

    /** 联调主线对话执行器和 MCP 注册表，不能只从测试直接调用 patrol.start / submit。 */
    @Test void chatDispatcherAndMcpRespectTheSameLivePatrol() throws Exception {
        db.db.update("""
                insert into pm_collab_grant_scope(team_id,revision,subject_type,subject_id,line_code,env_code,action_code,valid_until)
                values(?,1,'AGENT',?,'A','TEST','VIEW',?)
                """, team, worker, cmd.now().plusDays(1));
        var key=items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                worker,reviewer,"合成回归",List.of("checks-1"),"NORMAL",end.plusSeconds(3600))).id();
        var resources=mock(McpResourceService.class);
        when(resources.catalog()).thenReturn(new McpCatalogResponse(List.of(),List.of(),List.of(),List.of(),Map.of(),Map.of()));
        var runtime=new McpRuntimeService(resources,null,null);
        var factory=new StaticListableBeanFactory(Map.of("tools",execution.tools));
        ReflectionTestUtils.invokeMethod(runtime,"setCollaborationTools",factory.getBeanProvider(CollaborationTools.class));
        var gateway=mock(AiGatewayClient.class);
        var workspace=mock(AgentWorkspaceService.class);
        var memories=mock(AgentMemoryService.class);
        var chat=new AgentChatExecutionService(mapper,store,workspace,memories,gateway,List.of(),
                new AgentRunEventBroadcaster(),json,new cn.aslight.workhub.config.McpProperties(),"","8080","");
        ReflectionTestUtils.invokeMethod(chat,"setPatrolExecution",execution);
        var protocol=new com.fasterxml.jackson.databind.ObjectMapper();
        var list=protocol.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}
                """);
        var ordinary=protocol.readTree("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"list_mcp_targets","arguments":{}}}
                """);
        var previous=RequestContextHolder.getRequestAttributes();
        try {
            for (boolean review:List.of(false,true)) {
                execution.tick();
                var run=cmd.transaction(store::claim);
                assertNotNull(run);
                assertEquals(review?reviewer:worker,run.agentId());
                var request=new MockHttpServletRequest();
                request.setParameter("turn",run.toolToken());
                RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
                String answer=review?cmd.encode(Map.of("decision","ACCEPT","reason","材料完整")):report(true);
                doAnswer(invocation->{
                    var input=invocation.getArgument(0,cn.aslight.workhub.service.ai.AiAgentApiRequest.class);
                    assertEquals(execution.prompt(run,store.context(run).spec().objective()),input.prompt());
                    var tools=runtime.handle(list).at("/result/tools");
                    assertTrue(tools.isArray());
                    assertTrue(tools.toString().contains("list_collaboration_inbox"));
                    assertEquals(review,tools.toString().contains("review_collaboration_artifact"));
                    assertFalse(tools.toString().contains("list_mcp_targets"));
                    assertTrue(runtime.handle(ordinary).at("/result/isError").asBoolean());
                    return AiGatewayResult.succeeded(answer,"synthetic","synthetic",1);
                }).when(gateway).executeAgentApi(any());
                cmd.transaction(()->{chat.execute(run.id(),run.ownerToken());return null;});
                assertEquals("COMPLETED",store.get(run.id()).status());
                var expired=runtime.handle(list).at("/result/tools");
                assertTrue(expired.isArray());
                assertEquals(0,expired.size());
                assertTrue(runtime.handle(ordinary).at("/result/isError").asBoolean());
                cmd.transaction(()->{hooks.afterTurn(run.id());return null;});
                assertEquals(review?0:1,reports.count(run.id()));
            }
        } finally {
            RequestContextHolder.setRequestAttributes(previous);
        }
        verifyNoInteractions(workspace,memories);
        verify(gateway,times(2)).executeAgentApi(any());
        assertEquals("ACCEPTED",db.item(key,false).status());
        assertEquals(1,db.count("select count(*) from pm_collab_review where artifact_id=?",db.item(key,false).activeArtifactId()));
        System.out.println("C01 C04 mainline API + MCP controlled worker and reviewer, expired tools=0, reviews=1, workspace=0");
    }

    @Test void employeeAndReviewer() throws Exception {
        var key=items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                worker,reviewer,"合成核对",List.of("checks-1"),"NORMAL",end.plusSeconds(3600))).id();
        var v1=cycle(false,report(false));
        long delivered=System.nanoTime();
        new CollaborationInbox(cmd,acl).drain();
        assertEquals(1,db.count("select count(*) from pm_collab_inbox where item_id=? and event_type='ARTIFACT_READY'",key));
        children("inbox",1,0);
        assertEquals(1,db.count("select count(*) from pm_collab_inbox where item_id=? and event_type='ARTIFACT_READY'",key));
        long ms=(System.nanoTime()-delivered)/1000000;
        assertTrue(ms<60000);
        System.out.println("C09 delivered and restarted, single review notice within ms="+ms);
        assertFalse(cmd.strings(db.artifact(db.item(key,false).activeArtifactId()).gapsJson()).isEmpty());
        var conversation=mapper.findConversation(v1.conversationId());
        assertThrows(Rejected.class,()->cmd.transaction(()->{
            turns.delete(worker,conversation.id(),conversation.version(),actor.user());return null;
        }));
        cycle(true,cmd.encode(Map.of("decision","RETURN","reason","补证","missingEvidence",List.of("checks-1"))));
        var v2=cycle(false,report(true));
        assertTrue(evidence.permits(v1.id(),"findings-1","TICKET"));
        assertFalse(evidence.permits(v2.id(),"findings-1","TICKET"));
        cycle(true,cmd.encode(Map.of("decision","ACCEPT","reason","补证完整")));
        assertEquals("ACCEPTED",db.item(key,false).status());
        var ticket=ticketMapper.findLatestBySignature("A",team);
        assertNotNull(ticket);
        assertEquals(1,ticket.getOccurrenceCount());
        assertEquals(1,db.count("select count(*) from pm_collab_disposition where run_id=? and outcome='SENT'",v1.id()));
        assertEquals(0,db.count("select count(*) from pm_collab_disposition where run_id=?",v2.id()));
        assertEquals(4,db.count("select count(distinct conversation_id) from pm_collab_run_link where item_id=?",key));
        db.db.update("update pm_collab_item set hold_evidence=true where id=?",key);
        assertThrows(Rejected.class,()->evidence.guard(worker,conversation.id()));
        db.db.update("update pm_collab_item set hold_evidence=false where id=?",key);
        cmd.transaction(()->{turns.delete(worker,conversation.id(),conversation.version(),actor.user());return null;});
        assertNull(mapper.findConversation(conversation.id()));
        assertEquals(2,queries.artifacts(actor,key).size());
        System.out.println("C01 C03 C04 C05 C08 real claims, scoped execution, archived reports, four conversations, source removed "+key);
    }

    void transition(long ticket,String action,String sha) {
        var row=ticketMapper.findById(ticket);
        var input=fields("action",action,"expectedVersion",row.getVersion(),"note","合成流转","testOwner","tester",
                "acceptanceOwner","acceptor","testEnvCode","TEST","branchName","demo","repoName","demo",
                "commitSha",sha,"mrUrl","mr-"+sha.substring(0,1),"devSummary","合成交付","testSummary","已核对");
        var req=json.readValue(cmd.encode(input),IterationTicketTransitionRequest.class);
        cmd.transaction(()->tickets.transition(ticket,req,actor.user()));
        System.out.println("C11 ticket="+ticket+" "+action+" → "+ticketMapper.findById(ticket).getStatus());
    }

    @Test void alertAndManualTicket() throws Exception {
        String key=items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                worker,reviewer,"合成核对",List.of("checks-1"),"NORMAL",end.plusSeconds(3600))).id();
        var initial=cycle(false,report(true).replace("VERIFIED","UNVERIFIED"));
        assertNull(ticketMapper.findLatestBySignature("A",team));
        assertEquals(0,db.count("select count(*) from pm_collab_disposition where run_id=?",initial.id()));
        String back=cmd.encode(Map.of("decision","RETURN","reason","核实","missingEvidence",List.of("checks-1")));
        cycle(true,back);
        var verified=cycle(false,report(true));
        var ticket=ticketMapper.findLatestBySignature("A",team);
        assertNotNull(ticket);
        assertEquals(1,ticket.getOccurrenceCount());
        cycle(true,cmd.encode(Map.of("decision","ACCEPT","reason","核对完整")));
        key=items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                worker,reviewer,"独立原始巡检",List.of("checks-1"),"NORMAL",end.plusSeconds(3600))).id();
        db.db.update("update pm_agent_definition set enabled=false where id=?",reviewer);
        var doc=(ObjectNode)json.readTree(report(true));
        ((ObjectNode)doc.path("report").path("evidence").path(0)).put("locator",id());
        var fresh=cycle(false,cmd.encode(doc));
        assertEquals(2,ticketMapper.findById(ticket.getId()).getOccurrenceCount());
        assertEquals("MERGED",db.value("select outcome from pm_collab_disposition where run_id=? and channel='TICKET'",fresh.id()));
        assertEquals("SENT",db.value("select outcome from pm_collab_disposition where run_id=? and channel='INBOX'",fresh.id()));
        execution.tick();
        assertEquals("ESCALATED",db.item(key,false).status());
        String sha="a".repeat(40);
        for(String step:List.of("START_DEV","MARK_DEV_COMPLETED","SUBMIT_TEST","TEST_PASS","ACCEPT_PASS","CLOSE"))
            transition(ticket.getId(),step,sha);
        assertNull(ticketMapper.findById(ticket.getId()).getDevConversationId());
        db.db.update("update pm_agent_definition set enabled=true where id=?",reviewer);
        items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                worker,reviewer,"关闭后再现",List.of("checks-1"),"NORMAL",end.plusSeconds(3600)));
        ((ObjectNode)doc.path("report").path("evidence").path(0)).put("locator",id());
        var closed=cycle(false,cmd.encode(doc));
        assertEquals("CLOSED",db.value("select outcome from pm_collab_disposition where run_id=? and channel='TICKET'",closed.id()));
        assertEquals(1,db.count("select count(*) from pm_iteration_ticket where signature=?",team));
        assertEquals(2,ticketMapper.findLatestBySignature("A",team).getOccurrenceCount());
        cycle(true,cmd.encode(Map.of("decision","ACCEPT","reason","核对完整")));
        System.out.println("C05 C06 reviewer disabled, alert recorded, first verified="+verified.id()+" fresh="+fresh.id()+" closed not recreated");
    }

    String child(TeamHandoff h,String parent,String kind,String employee,List<String> requirements) {
        var grants=List.of(new Grant("USER",actor.user(),scope,List.of("VIEW","ASSIGN","REVIEW","ASSIST"),null),
                new Grant("AGENT",employee,scope,List.of("WORK"),null),new Grant("AGENT",reviewer,scope,List.of("REVIEW"),null));
        String target=teams.save(actor,null,new TeamInput(id(),null,id(),kind,reviewer,actor.user(),
                end.plusSeconds(86400),true,false,null,grants)).id();
        var req=h.request(actor,parent,new TeamHandoff.Request(id(),db.item(parent,false).version(),target,
                "合成核查",end.plusSeconds(1800),requirements));
        h.decide(actor,req.id(),new Action(id(),1L,"确认",employee,end.plusSeconds(3600),null,null,"ACCEPT",null));
        return db.value("select child_id from pm_collab_assist where id=?",req.id());
    }

    void accept(String key) {
        var i=db.item(key,false);
        var art=db.artifact(i.activeArtifactId());
        items.act(actor,key,"reviews",new Action(id(),i.version(),"完整",null,null,art.id(),art.versionNo(),"ACCEPT",null));
    }


    void ticketPage(TeamHandoff handoff,TicketBridge bridge,long number,String stage,String user,String employee,String key) throws Exception {
        var server=new org.apache.catalina.startup.Tomcat();
        var folder=java.nio.file.Files.createTempDirectory("wh319").toString();
        server.setBaseDir(folder);
        server.setPort(0);
        server.getConnector().setProperty("address","127.0.0.1");
        var context=server.addContext("",folder);
        var web=new org.springframework.web.context.support.AnnotationConfigWebApplicationContext();
        web.register(CollaborationMysqlTest.LocalMvc.class);
        web.addBeanFactoryPostProcessor(factory->{
            factory.registerSingleton("controller",new cn.aslight.workhub.controller.agent.CollaborationController(
                    teams,new PatrolPlans(cmd,acl,items),items,queries));
            factory.registerSingleton("governance",new cn.aslight.workhub.controller.agent.GovernanceController(
                    new Governance(cmd,acl),new CollaborationAudit(cmd,acl),new QualitySamples(cmd,acl)));
            factory.registerSingleton("handoff",new cn.aslight.workhub.controller.agent.HandoffController(
                    new CollaborationInbox(cmd,acl),handoff,bridge));
            factory.registerSingleton("ticket",new cn.aslight.workhub.controller.ticket.IterationTicketController(tickets));
            factory.registerSingleton("errors",new cn.aslight.workhub.controller.agent.CollaborationErrors());
        });
        var token=id();
        var controller=new org.springframework.web.servlet.DispatcherServlet(web) {
            @Override protected void doService(jakarta.servlet.http.HttpServletRequest req,
                    jakarta.servlet.http.HttpServletResponse res) throws Exception {
                if (!("Bearer "+token).equals(req.getHeader("Authorization"))) {res.sendError(401);return;}
                var wrapped=new jakarta.servlet.http.HttpServletRequestWrapper(req) {
                    @Override public java.security.Principal getUserPrincipal() {
                        return new org.springframework.security.authentication.TestingAuthenticationToken(
                                user,null,"agent:manage","agent:view","agent:task:operate");
                    }
                };
                if("GET".equals(req.getMethod())) super.doService(wrapped,res);
                else cmd.transaction(()->{
                    try {super.doService(wrapped,res);}
                    catch(Exception ex){throw new IllegalStateException(ex);}
                    return null;
                });
            }
        };
        org.apache.catalina.startup.Tomcat.addServlet(context,"mvc",controller).setLoadOnStartup(1);
        context.addServletMappingDecoded("/","mvc");
        try {
            server.start();

            var browser=new ProcessBuilder("python3","../../workhub-web/tests/ticket-browser.py")
                    .redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try(var pipe=browser.outputWriter()){
                pipe.write(cmd.encode(Map.of("port",server.getConnector().getLocalPort(),"number",number,"token",token,
                        "stage",stage,"user",user,"employee",employee,"item",key))+"\n");
            }
            assertEquals(0,browser.waitFor());
        }finally{server.stop();server.destroy();}
    }

    @Test void originalSwitchOff() throws Exception {
        items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                worker,reviewer,"原开关关闭核对",List.of("checks-1"),"NORMAL",end.plusSeconds(3600)));
        db.db.update("update pm_collab_team set auto_review=false where id=?",team);
        cycle(false,report(true));
        long number=ticketMapper.findLatestBySignature("A",team).getId();
        for(String step:List.of("START_DEV","MARK_DEV_COMPLETED","SUBMIT_TEST","TEST_PASS")) {
            transition(number,step,"d".repeat(40));
            assertNull(ticketMapper.findById(number).getDevConversationId());
            assertNull(ticketMapper.findById(number).getAcceptanceConversationId());
            assertNull(cmd.transaction(store::claim));
        }
        System.out.println("C11a C11b original switches off, no dev/acceptance conversations or extra run");
    }

    @Test void retestingDoesNotReusePriorConclusions() throws Exception {
        items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                worker,reviewer,"重验意见隔离",List.of("checks-1"),"NORMAL",end.plusSeconds(3600)));
        db.db.update("update pm_collab_team set auto_review=false where id=?",team);
        cycle(false,report(true));
        long number=ticketMapper.findLatestBySignature("A",team).getId();
        String first="a".repeat(40), next="c".repeat(40);
        for (String step:List.of("START_DEV","MARK_DEV_COMPLETED","SUBMIT_TEST","TEST_REJECT"))
            transition(number,step,first);
        assertEquals("合成流转",ticketMapper.findById(number).getTestSummary());
        for (String step:List.of("MARK_DEV_COMPLETED","SUBMIT_TEST")) transition(number,step,first);
        assertNull(ticketMapper.findById(number).getTestSummary());
        transition(number,"TEST_PASS",first);
        assertEquals("已核对",ticketMapper.findById(number).getTestSummary());
        transition(number,"ACCEPT_REJECT",first);
        assertEquals("合成流转",ticketMapper.findById(number).getAcceptanceSummary());
        for (String step:List.of("MARK_DEV_COMPLETED","SUBMIT_TEST")) transition(number,step,next);
        for (String step:List.of("TEST_PASS","ACCEPT_PASS")) {
            var body=fields("action",step,"expectedVersion",ticketMapper.findById(number).getVersion());
            var input=json.readValue(cmd.encode(body),IterationTicketTransitionRequest.class);
            cmd.transaction(()->tickets.transition(number,input,actor.user()));
        }
        var current=ticketMapper.findById(number);
        assertEquals("PENDING_RELEASE",current.getStatus());
        assertEquals("PASS",current.getTestResult());
        assertEquals("PASS",current.getAcceptanceResult());
        assertNull(current.getTestSummary());
        assertNull(current.getAcceptanceSummary());
        assertEquals(2,db.count("""
                select count(*) from pm_iteration_ticket_log
                where ticket_id=? and action_type='REJECT' and note like '%合成流转%'
                """,number));
        assertNull(cmd.transaction(store::claim));
    }

    @Test void ticketRoundTrip() throws Exception {
        var parent=items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                worker,reviewer,"合成核对",List.of("checks-1"),"NORMAL",end.plusSeconds(3600))).id();
        db.db.update("update pm_collab_team set auto_review=false where id=?",team);
        cycle(false,report(true));
        var ticket=ticketMapper.findLatestBySignature("A",team);
        long number=ticket.getId();
        var handoff=new TeamHandoff(cmd,acl);
        handoff.items=items;
        var bridge=new TicketBridge(cmd,acl,handoff,mapper,ticketMapper,reports,declarations);
        boolean browser="isolated".equals(System.getenv("WH319_BROWSER"));
        for(String letter:List.of("a","c")) {
            String baseline=null,sha=letter.repeat(40);
            var expected=new TreeMap<String,TicketEvidence.Delivery>();
            expected.put("repo1",new TicketEvidence.Delivery("repo1","demo",sha,"mr-"+letter,true));
            expected.put("repo2",new TicketEvidence.Delivery("repo2","demo","b".repeat(40),"mr-b",true));
            for(boolean dev:List.of(true,false)) {
                String employee=id();
                var cfg=new AgentConfiguration(employee,"synthetic",1L,"synthetic",List.of(scope),2,60,1);
                mapper.insertAgent(new AgentDefinitionEntity(employee,employee,cmd.encode(cfg),true,"synthetic-staff",1,cmd.now(),cmd.now()));
                String key=child(handoff,parent,dev?"DEVELOPMENT":"TEST",employee,dev?List.of("repo1","repo2"):List.of("checks-1"));
                if (!dev) transition(number,"SUBMIT_TEST",sha);
                var body=fields("expectedVersion",ticketMapper.findById(number).getVersion(),"action",dev?"START_DEV":"TEST_PASS",
                        "devAgentId",employee,"autoAiDev",dev,"autoAiAcceptance",!dev,"acceptanceAgentId",employee,
                        "branchName","demo","note","合成服务验证");
                if(browser && (!dev || letter.equals("a"))) {
                    ticketPage(handoff,bridge,number,dev?"START_DEV":"TEST_PASS",dev?"交付负责人":"测试负责人",employee,key);
                } else if(dev && letter.equals("c")) {
                    var req=new IterationTicketAiTriggerRequest(ticketMapper.findById(number).getVersion(),"DEV",employee,"demo","重验");
                    cmd.transaction(()->tickets.triggerAiStage(number,req,actor.user()));
                } else cmd.transaction(()->tickets.transition(number,json.readValue(cmd.encode(body),IterationTicketTransitionRequest.class),actor.user()));
                var run=cmd.transaction(store::claim);
                assertNotNull(run);
                assertEquals(employee,run.agentId());
                var doc=(ObjectNode)json.readTree(report(true));
                ((ObjectNode)doc.path("report")).put("reportType",dev?"CODE_REVIEW":"GENERAL");
                cmd.transaction(()->{
                    if (dev) for(var row:expected.values())
                        store.recordToolEvent(run.id(),"delivery:"+row.repository(),AgentDeliveryVerificationService.EVENT_KIND,
                                fields("status","VERIFIED","projectPath",row.repository(),"branch",row.branch(),"declaredCommit",
                                        row.sha(),"headCommit",row.sha(),"mrUrl",row.mr()));
                    reports.save(run,doc,id());
                    store.finishChat(run.id(),run.ownerToken(),"合成",null,null,null);
                    return null;
                });
                cmd.transaction(()->{hooks.afterTurn(run.id());return null;});
                var link=new TicketBridge.Link(id(),1L,run.id(),Long.toString(number),expected,baseline,null,Set.of("checks-1"));
                bridge.link(actor,key,link);
                accept(key);
                baseline=db.value("select baseline_digest from pm_collab_handoff where item_id=?",key);
                assertEquals(dev?"DEVELOPMENT_COMPLETED":"PENDING_ACCEPTANCE",ticketMapper.findById(number).getStatus());
                System.out.println("C11 original ticket="+number+" run="+run.id()+" dev="+dev+" baseline="+baseline);
            }
            if(letter.equals("a")) {
                if(browser) ticketPage(handoff,bridge,number,"ACCEPT_REJECT",actor.user(),"",parent);
                else transition(number,"ACCEPT_REJECT",sha);
                var change=fields("expectedVersion",ticketMapper.findById(number).getVersion(),"commitSha","c".repeat(40));
                cmd.transaction(()->tickets.update(number,json.readValue(cmd.encode(change),IterationTicketUpdateRequest.class),actor.user()));
                assertEquals(2,db.count("select count(*) from pm_collab_handoff where ticket_id=? and expired_at is not null",Long.toString(number)));
            } else if(browser) ticketPage(handoff,bridge,number,"ACCEPT_PASS",actor.user(),"",parent);
            else transition(number,"ACCEPT_PASS",sha);
        }
        assertEquals("PENDING_RELEASE",ticketMapper.findById(number).getStatus());
        assertEquals(2,db.count("select count(*) from pm_collab_handoff where ticket_id=? and expired_at is null",Long.toString(number)));
        assertTrue(queries.ticketLinks(actor,number).size()>=4);
        assertTrue(queries.ticketLinks(Subject.human(id()),number).isEmpty());
        if(browser) {
            items.act(actor,parent,"escalations",new Action(id(),db.item(parent,false).version(),"转人工复核",null,null,null,null,null,null));
            ticketPage(handoff,bridge,number,"TAKEOVER",actor.user(),"",parent);
            assertEquals(actor.user(),db.item(parent,false).takenBy());
        }
        String agent=id();
        var cfg=new AgentConfiguration(agent,"synthetic",1L,"synthetic",List.of(scope),2,60,1);
        mapper.insertAgent(new AgentDefinitionEntity(agent,agent,cmd.encode(cfg),true,"synthetic-staff",1,cmd.now(),cmd.now()));
        var request=new IterationTicketAiTriggerRequest(ticketMapper.findById(number).getVersion(),"POST_RELEASE_CHECK",agent,null,null);
        assertThrows(IllegalArgumentException.class,()->cmd.transaction(()->tickets.triggerAiStage(number,request,actor.user())));
        // 仅在空白合成工单上置入已上线夹具，不执行发布动作。
        assertEquals(1,db.db.update("update pm_iteration_ticket set status='RELEASED',released_at=?,release_version='fixture-1' where id=? and status='PENDING_RELEASE'",cmd.now(),number));
        assertNull(cmd.transaction(store::claim));
        cmd.transaction(()->tickets.triggerAiStage(number,request,actor.user()));
        var verifyRun=cmd.transaction(store::claim);
        assertEquals("TICKET_VERIFY",mapper.findConversation(verifyRun.conversationId()).source());
        var verification=(ObjectNode)json.readTree(report(true));
        ((ObjectNode)verification.path("report")).put("reportType","GENERAL");
        cmd.transaction(()->{
            reports.save(verifyRun,verification,id());
            store.finishChat(verifyRun.id(),verifyRun.ownerToken(),"只读复核",null,null,null);
            return null;
        });
        cmd.transaction(()->{hooks.afterTurn(verifyRun.id());return null;});
        var check=child(handoff,parent,"TEST",agent,List.of("checks-1"));
        var digest=db.value("select baseline_digest from pm_collab_handoff where ticket_id=? and phase='TICKET_DEV' and expired_at is null",Long.toString(number));
        bridge.link(actor,check,new TicketBridge.Link(id(),1L,verifyRun.id(),Long.toString(number),null,digest,"fixture-1",Set.of("checks-1")));
        accept(check);
        assertEquals("RELEASED",ticketMapper.findById(number).getStatus());
        assertTrue(queries.ticketLinks(actor,number).stream().anyMatch(x->"TICKET_VERIFY".equals(x.get("phase"))));
        if(browser) ticketPage(handoff,bridge,number,"VERIFY_RESULT",actor.user(),"",check);
        System.out.println("C11b RELEASED fixture explicit verify "+verifyRun.id()+" reverse links="+queries.ticketLinks(actor,number).size());
        System.out.println("C11 real ticket changed, D and Q expired; release not triggered");
    }

    // 独立测试子进程。只在隔离库由父进程创建的已知合成员工上模拟中断。
    public static void main(String[] args) throws Exception {
        if(!"isolated".equals(System.getenv("WH319_RUNTIME")) || args.length!=5) throw new IllegalStateException();
        var app=new PatrolRuntimeMysqlTest();
        app.worker=UUID.fromString(args[1]).toString();
        app.setup(null);
        var employee=app.mapper.findAgent(app.worker);
        if(!"synthetic-worker".equals(employee.ownerName())) throw new IllegalStateException();
        var d=new AgentScheduleDispatcher(app.mapper,app.turns,app.json,app.cmd.tx);
        ReflectionTestUtils.setField(d,"clock",Clock.fixed(Instant.parse(args[2]),ZoneOffset.UTC));
        ReflectionTestUtils.setField(d,"patrolPlans",new PatrolPlans(app.cmd,app.acl,app.items));
        System.out.println("C02 pid="+ProcessHandle.current().pid()+" step="+args[0]+" worker="+app.worker);
        var barrier=Path.of(args[3]);
        Files.createFile(barrier.resolve(args[4]));
        while(!Files.exists(barrier.resolve("go"))) Thread.sleep(10);
        switch(args[0]) {
            case "rollback" -> app.cmd.transaction(()->{
                ReflectionTestUtils.invokeMethod(d,"takeDue",app.worker);
                Runtime.getRuntime().halt(71);
                return null;
            });
            case "claim" -> { d.dispatchDue(); Runtime.getRuntime().halt(72); }
            case "enqueue" -> { app.execution.tick(); Runtime.getRuntime().halt(73); }
            case "restart" -> app.execution.tick();
            case "inbox" -> new CollaborationInbox(app.cmd,app.acl).drain();
            default -> throw new IllegalArgumentException();
        }
    }

    void children(String step,int count,int exit) throws Exception {
        var barrier=Files.createTempDirectory("dispatch319");
        var nodes=new ArrayList<Process>();
        try {
            for(int i=0;i<count;i++) nodes.add(new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-XX:TieredStopAtLevel=1","-XX:ActiveProcessorCount=2","-Djava.io.tmpdir="+System.getProperty("java.io.tmpdir"),
                    "-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),
                    getClass().getName(),step,worker,end.toString(),barrier.toString(),"node"+i).inheritIO().start());
            for(int i=0;i<count;i++) {
                for(int k=0;k<1200 && nodes.get(i).isAlive() && !Files.exists(barrier.resolve("node"+i));k++) Thread.sleep(50);
                assertTrue(Files.exists(barrier.resolve("node"+i)));
            }
            Files.createFile(barrier.resolve("go"));
            for(var node:nodes) {
                assertTrue(node.waitFor(60,java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(exit,node.exitValue());
                System.out.println("C02 test child "+node.pid()+" exit="+exit);
            }
        } finally {for(var node:nodes) if(node.isAlive()) node.destroyForcibly();}
    }

    @Test void dispatchCompetition() throws Exception {
        start=end;
        end=end.plusSeconds(3600);
        db.db.update("""
                update pm_agent_definition set schedule_mode='CRON',cron_expression='0 0 * * * *',schedule_enabled=1,
                next_run_at=?,schedule_instruction='synthetic',schedule_version=1 where id=?
                """,utc(end),worker);
        var plans=new PatrolPlans(cmd,acl,items);
        var plan=plans.save(actor,null,new PlanInput(id(),null,team,worker,scope,List.of("checks-1"),
                "Asia/Shanghai",60,true,start,1L));
        db.db.update("update pm_agent_definition set zone_id='Asia/Tokyo',schedule_version=2 where id=?",worker);
        assertThrows(Rejected.class,()->cmd.transaction(()->plans.claim(mapper.findAgent(worker),false,utc(end))));
        plans.save(actor,plan.id(),new PlanInput(id(),1L,team,worker,scope,List.of("checks-1"),
                "Asia/Tokyo",60,true,start,2L));
        assertTrue(db.count("select count(*) from pm_collab_due where plan_id=? and state='REPLACED'",plan.id())>0);
        children("rollback",1,71);
        assertEquals(2,mapper.findAgent(worker).scheduleVersion());
        children("claim",2,72);
        assertEquals(3,mapper.findAgent(worker).scheduleVersion());
        assertEquals(1,db.count("select count(*) from pm_collab_due where plan_id=? and state='CLAIMED'",plan.id()));
        var key=db.value("select id from pm_collab_item where team_id=? and attempt_id is not null",team);
        var a=db.attempt(db.item(key,false).attemptId(),false);
        assertThrows(IllegalStateException.class,()->cmd.transaction(()->{
            ReflectionTestUtils.invokeMethod(execution,"enqueue",a);
            assertEquals(1,db.count("select count(*) from pm_collab_run_link where attempt_id=?",a.id()));
            throw new IllegalStateException("模拟入队回填后中断");
        }));
        assertEquals(0,db.count("select count(*) from pm_agent_run where agent_id=?",worker));
        assertEquals("QUEUED",db.attempt(a.id(),false).status());
        children("enqueue",1,73);
        children("restart",1,0);
        assertEquals(1,db.count("select count(*) from pm_agent_run where agent_id=?",worker));
        var completed=cycle(false,report(true));
        assertEquals("SCHEDULE",mapper.findConversation(completed.conversationId()).source());
        assertEquals(1,db.count("select count(*) from pm_agent_run where agent_id=?",worker));
        cycle(true,cmd.encode(Map.of("decision","ACCEPT","reason","核对完整")));
        assertEquals("ACCEPTED",db.item(key,false).status());
        plans.save(actor,plan.id(),new PlanInput(id(),2L,team,worker,scope,List.of("checks-1"),
                "Asia/Tokyo",60,false,start,3L));
        var next=mapper.findAgent(worker).nextRunAt();
        var old=new AgentScheduleDispatcher(mapper,turns,json,cmd.tx);
        ReflectionTestUtils.setField(old,"clock",Clock.fixed(instant(next),ZoneOffset.UTC));
        ReflectionTestUtils.setField(old,"patrolPlans",plans);
        old.dispatchDue();
        var original=cmd.transaction(store::claim);
        assertNotNull(original);
        assertNull(db.forRun(original.id()));
        assertEquals("SCHEDULE",mapper.findConversation(original.conversationId()).source());
        var doc=(ObjectNode)json.readTree(report(true));
        String signature=id();
        ((ObjectNode)doc.path("report").path("findings").path(0)).put("signature",signature);
        clearInvocations(notifications);
        cmd.transaction(()->{
            reports.save(original,doc,id());
            store.finishChat(original.id(),original.ownerToken(),"原巡检",null,null,null);
            return null;
        });
        cmd.transaction(()->{hooks.afterTurn(original.id());return null;});
        assertNotNull(ticketMapper.findLatestBySignature("A",signature));
        assertFalse(mockingDetails(notifications).getInvocations().isEmpty());
        assertEquals(1,db.count("select count(*) from pm_collab_due where plan_id=? and state='CLAIMED'",plan.id()));
        System.out.println("C20 online unbind, legacy SCHEDULE run="+original.id()+" new ticket and local notice OK");
        db.db.update("update pm_agent_definition set schedule_enabled=0 where id=?",worker);
        db.db.update("update pm_collab_plan set enabled=0,active_agent=null where id=?",plan.id());
        System.out.println("C02 two dispatchers, before-commit rollback, after-link rollback, single original SCHEDULE "+completed.id());
    }

    @Test void governedLedgerAndAudit() throws Exception {
        String period=YearMonth.now(ZoneId.of("Asia/Shanghai")).toString();
        db.db.update("insert into pm_collab_quota(team_id,period_key,pool,max_runs,max_seconds) values(?,?,'NORMAL',2,120)",team,period);
        String key=items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                worker,reviewer,"合成核对",List.of("checks-1"),"NORMAL",end.plusSeconds(3600))).id();
        execution.tick();
        assertEquals(60,db.count("select reserved_seconds from pm_collab_quota where team_id=?",team));
        cycle(false,report(true));
        cycle(true,cmd.encode(Map.of("decision","ACCEPT","reason","核对完整")));
        assertEquals(2,db.count("select used_runs from pm_collab_quota where team_id=?",team));
        assertEquals(0,db.count("select reserved_seconds from pm_collab_quota where team_id=?",team));
        var audit=new CollaborationAudit(cmd,acl);
        assertFalse(audit.rows(actor,false,true).isEmpty());
        assertEquals(4,audit.rows(actor,true,false).size());
        assertEquals(2L,((Number)audit.quotas(actor,team).getFirst().get("used_runs")).longValue());
        assertTrue(audit.quotas(Subject.human(id()),team).isEmpty());
        var month=YearMonth.now(ZoneId.of("Asia/Shanghai")).minusMonths(1);
        db.db.update("update pm_collab_review set created_at=? where item_id=?",month.atDay(10).atStartOfDay(),key);
        var samples=new QualitySamples(cmd,acl);
        for(int n=0;n<2;n++) assertEquals("FROZEN",samples.batch(actor,
                new QualitySamples.Batch(id(),1L,team,month.toString())).status());
        var selected=samples.list(actor).stream().filter(s->key.equals(s.get("itemId"))).findFirst().orElseThrow();
        var decision=new QualitySamples.Decision(id(),1L,"EFFECTIVE","独立复核",(String)selected.get("artifactId"));
        var result=samples.decide(actor,(String)selected.get("id"),decision);
        assertEquals(result,samples.decide(actor,(String)selected.get("id"),decision));
        assertEquals(1,db.count("select count(*) from pm_collab_sample where team_id=?",team));
        var impact=samples.impact(actor).stream().filter(row->team.equals(row.get("team_id"))).findFirst().orElseThrow();
        for(var k:List.of("candidates","chosen","reviewed","effective")) assertEquals(1,((Number)impact.get(k)).intValue());
        assertTrue(samples.impact(Subject.human(id())).isEmpty());
        System.out.println("C19 effective=1/1 isolated impact, replay unchanged");
        System.out.println("C18 C19 actual dispatch reserve=60, settled runs=2 reserved=0; audit and sample replay="+result.id());
    }

    @Test void governedRevocation() {
        var grants=List.of(new Grant("USER",actor.user(),scope,List.of("VIEW","ASSIGN","MANAGE","REVIEW","TAKEOVER","ASSIST","GOVERN","SAMPLE","AUDIT","EXPORT"),null),
                new Grant("AGENT",worker,scope,List.of("WORK"),null),
                new Grant("AGENT",reviewer,scope,List.of("VIEW","REVIEW"),null));
        String parent=teams.save(actor,null,new TeamInput(id(),null,id(),"INSPECTION",reviewer,actor.user(),
                end.plusSeconds(172800),true,true,null,grants)).id();
        db.db.update("update pm_collab_team set parent_id=? where id=?",parent,team);
        for(String t:List.of(parent,team))
            db.db.update("insert into pm_collab_quota(team_id,period_key,pool,max_runs,max_seconds) values(?,?,'NORMAL',2,120)",
                    t,YearMonth.now(ZoneId.of("Asia/Shanghai")).toString());
        var key=items.create(actor,new NewItem(id(),null,team,"SPECIAL_INSPECTION",scope,new Window(start,end),
                worker,reviewer,"合成核对",List.of("checks-1"),"NORMAL",end.plusSeconds(3600))).id();
        execution.tick();
        var run=cmd.transaction(store::claim);
        assertEquals(worker,run.agentId());
        assertEquals(120,db.count("select sum(reserved_seconds) from pm_collab_quota where team_id in (?,?)",parent,team));
        db.db.update("update pm_collab_team set enabled=false where id=?",parent);
        assertThrows(Rejected.class,()->execution.start(run));
        cmd.transaction(()->{store.finish(run.id(),run.ownerToken(),"FAILED",null,"组织撤权");return null;});
        evidence.finish(mapper.findRun(run.id()));
        assertEquals(0,reports.count(run.id()));
        assertEquals(0,db.count("select sum(reserved_seconds+used_runs) from pm_collab_quota where team_id in (?,?)",parent,team));
        assertThrows(Rejected.class,()->acl.visible(actor,key,false));
        System.out.println("C16 C18 parent and child reserved 60 each, revoked before start, both released "+key);
    }
}
