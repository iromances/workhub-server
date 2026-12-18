package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.service.agent.AgentAccessService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import tools.jackson.databind.ObjectMapper;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="WH319_LOAD",matches="isolated")
class CollaborationLoadTest {
    @Test void c20() throws Exception {
        try(var source=new com.zaxxer.hikari.HikariDataSource()) {
        source.setMaximumPoolSize(24);
        source.setJdbcUrl("jdbc:mysql://127.0.0.1:33319/wh319_http_r3?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC");
        source.setUsername("synthetic319");
        source.setPassword(System.getenv("WH319_DB_PASSWORD"));
        var db=new CollaborationStore(new JdbcTemplate(source));
        assertEquals(100000,db.count("select count(*) from pm_collab_item"));
        assertEquals(1000000,db.count("select count(*) from pm_collab_outbox"));
        var cmd=new CollaborationCommands(db,new CollaborationSwitches(true,false,true,false,true),new ObjectMapper(),
                new DataSourceTransactionManager(source));
        var access=mock(AgentAccessService.class);
        when(access.actor("lead-user")).thenReturn(new AgentAccessService.Actor("lead-user",Set.of("agent:view")));
        var acl=new CollaborationAccess(access,mock(AgentMapper.class),cmd);
        var queries=new PatrolQueries(cmd,acl);
        var inbox=new CollaborationInbox(cmd,acl);
        assertEquals(100,db.count("select count(*) from pm_collab_membership"));
        assertEquals(10,db.count("select count(*) from pm_collab_team"));
        var pending=db.count("select count(*) from pm_collab_outbox where delivered_at is null");
        System.out.println("C20 synthetic agents=100 teams=10 items=100000 events=1000000 pending="+pending);
        long begin=System.nanoTime();
        for(int i=0;i<10;i++) inbox.drain();
        assertEquals(0,db.count("select count(*) from pm_collab_outbox where delivered_at is null"));
        assertEquals(1000,db.count("select count(*) from pm_collab_inbox"));
        System.out.println("C20 recovery 1000 in ms="+(System.nanoTime()-begin)/1000000);
        var list=new ConcurrentLinkedQueue<Long>();
        var detail=new ConcurrentLinkedQueue<Long>();
        var errors=new AtomicInteger();
        var items=new PatrolItems(cmd,acl);
        var teams=new CollaborationTeams(cmd,acl);
        var server=new org.apache.catalina.startup.Tomcat();
        server.setBaseDir(java.nio.file.Files.createTempDirectory("wh319-load").toString());
        server.setPort(0);
        server.getConnector().setProperty("address","127.0.0.1");
        var context=server.addContext("",System.getProperty("java.io.tmpdir"));
        var web=new org.springframework.web.context.support.AnnotationConfigWebApplicationContext();
        web.register(CollaborationMysqlTest.LocalMvc.class);
        web.addBeanFactoryPostProcessor(factory->{
            factory.registerSingleton("controller",new cn.aslight.workhub.controller.agent.CollaborationController(
                    teams,new PatrolPlans(cmd,acl,items),items,queries));
            factory.registerSingleton("errors",new cn.aslight.workhub.controller.agent.CollaborationErrors());
        });
        var sessions=java.util.stream.IntStream.range(0,20).mapToObj(n->"Bearer "+id()).toList();
        var controller=new org.springframework.web.servlet.DispatcherServlet(web) {
            @Override protected void doService(jakarta.servlet.http.HttpServletRequest req,
                    jakarta.servlet.http.HttpServletResponse res) throws Exception {
                if(!sessions.contains(req.getHeader("Authorization"))){res.sendError(401);return;}
                super.doService(new jakarta.servlet.http.HttpServletRequestWrapper(req) {
                    @Override public java.security.Principal getUserPrincipal() {
                        return new org.springframework.security.authentication.TestingAuthenticationToken("lead-user",null,"agent:view");
                    }
                },res);
            }
        };
        org.apache.catalina.startup.Tomcat.addServlet(context,"mvc",controller).setLoadOnStartup(1);
        context.addServletMappingDecoded("/","mvc");
        try {
        server.start();
        String root="http://127.0.0.1:"+server.getConnector().getLocalPort()+"/api/agent-collaboration/items";
        try(var client=java.net.http.HttpClient.newBuilder().proxy(java.net.http.HttpClient.Builder.NO_PROXY).build()) {
            assertEquals(401,client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(root)).header("Authorization","invalid").build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        var workers=new ArrayList<Future<?>>();
        var active=new AtomicInteger();
        boolean smoke="smoke".equals(System.getenv("WH319_SAMPLE"));

        long start=System.nanoTime();
        long warm=start+(smoke?2L:120L)*1000000000L;
        long stop=warm+(smoke?6L:600L)*1000000000L;
        System.out.println("C20 HTTP Tomcat MVC MySQL sessions=20 smoke="+smoke+" warmup="+(warm-start)/1000000000+" sample="+(stop-warm)/1000000000+" "+Instant.now());
        try(var pool=Executors.newFixedThreadPool(20)) {
            for(int i=0;i<20;i++) {
                int team=i%10;
                String token=sessions.get(i);
                workers.add(pool.submit(()->{
                    int pairs=0;
                    try(var client=java.net.http.HttpClient.newBuilder().proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                            .version(java.net.http.HttpClient.Version.HTTP_1_1).build()) {
                    while(System.nanoTime()<stop) {
                        long t=System.nanoTime();
                        try {
                            var rows=get(client,root+"?teamId=P"+team+"&page=1&size=20",token,cmd.json);
                            if(rows.path("total").asLong()!=10000 || rows.path("items").size()!=20) throw new IllegalStateException();
                            long mid=System.nanoTime();
                            if(t>=warm) list.add((mid-t)/1000000);
                            String key=rows.path("items").path(0).path("id").asText();
                            if(!key.equals(get(client,root+"/"+key,token,cmd.json).path("id").asText())) throw new IllegalStateException();
                            if(t>=warm) pairs++;
                            if(t>=warm) detail.add((System.nanoTime()-mid)/1000000);
                        } catch(Exception ex) {
                            if(errors.incrementAndGet()==1) System.out.println("C20 error "+ex.getClass().getSimpleName());
                        }
                    }
                    }
                    if(pairs>0) active.incrementAndGet();
                }));
            }
        }
        for(var worker:workers) worker.get();
        assertEquals(20,active.get());
        long first=p95(list),second=p95(detail);
        double rate=errors.get()*100.0/(list.size()+detail.size()+errors.get());
        System.out.println("C20 "+Instant.now()+" lists="+list.size()+" detail="+detail.size()+" listP95ms="+first+
                " detailP95ms="+second+" errors="+errors+" errorPercent="+rate);
        assertTrue(first<=1000 && second<=2000 && rate<1);
        } finally {server.stop();server.destroy();}
        }
    }

    private tools.jackson.databind.JsonNode get(java.net.http.HttpClient client,String url,String token,ObjectMapper json) throws Exception {
        var request=java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).header("Authorization",token)
                .timeout(Duration.ofSeconds(10)).build();
        var result=client.send(request,java.net.http.HttpResponse.BodyHandlers.ofByteArray());
        if(result.statusCode()!=200) throw new java.io.IOException("HTTP "+result.statusCode());
        var body=json.readTree(result.body());
        if(body.path("code").asInt(-1)!=0) throw new IllegalStateException();
        return body.path("data");
    }

    private long p95(Collection<Long> samples) {
        var sorted=samples.stream().sorted().toList();
        return sorted.get((int)Math.ceil(sorted.size()*.95)-1);
    }
}
