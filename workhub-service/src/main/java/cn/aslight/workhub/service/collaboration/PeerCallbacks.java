package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import com.sun.net.httpserver.*;
import java.io.*;
import java.time.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

/** 由受信宿主挂到独立回环监听器。回调不落正文，只提前既有轮询。 */
@Component
public class PeerCallbacks implements HttpHandler {
    private final CollaborationCommands cmd;
    private final PeerRegistry peers;
    private final CollaborationStore db;
    private record Watch(String id,String peerId,String taskId,String attemptId,String actor,long peerVersion,
                         String tokenHash,LocalDateTime expiresAt,String status,int failures) {}

    public PeerCallbacks(CollaborationCommands cmd,PeerRegistry peers) {
        this.cmd=cmd;
        this.peers=peers;
        this.db=cmd.store;
    }

    static void subscribe(CollaborationCommands cmd,String peer,String actor,String attempt,String task,
                          EvidenceProtocol adapter,PeerRegistry.Binding binding) {
        var db=cmd.store;
        var now=cmd.now();
        String key=id(),secret=id()+id();
        if(db.db.update("""
                insert ignore into pm_collab_watch(id,peer_id,task_id,attempt_id,actor,peer_version,token_hash,expires_at,next_at,status)
                select ?,id,?,?,?,version,?,?,?,'ACTIVE' from pm_collab_peer where id=? and enabled=true
                """,key,task,attempt,actor,hash(secret),now.plusMinutes(15),now.plusSeconds(15),peer)==0) return;
        if(binding.callbackPort()==0) return;
        try {
            adapter.subscribe(task,key,binding.callbackPort(),secret,binding.token());
        } catch(IOException|Rejected ex) {
            cmd.audit(id(),binding.teamId(),db.attempt(attempt,false).itemId(),"peer/"+peer,"SUBSCRIBE",key,1,"POLL_ONLY");
        } catch(InterruptedException ex) { Thread.currentThread().interrupt(); }
    }

    @Override public void handle(HttpExchange exchange) throws IOException {
        int code=401;
        try {
            var path=exchange.getRequestURI().toString();
            if(!cmd.switches.enabled() || !cmd.switches.a2a() || !exchange.getRemoteAddress().getAddress().isLoopbackAddress()
                    || !exchange.getRequestMethod().equals("POST") || !path.matches("/callbacks/[a-f0-9-]{36}")) throw denied();
            var row=db.one(Watch.class,"""
                    select w.* from pm_collab_watch w join pm_collab_peer p on p.id=w.peer_id
                    where w.id=? and w.status='ACTIVE' and w.expires_at>? and p.enabled and p.version=w.peer_version
                    """,path.substring(11),cmd.now());
            var auth=exchange.getRequestHeaders().getFirst("Authorization");
            if(row==null || auth==null || !auth.startsWith("Bearer ") || !MessageDigest.isEqual(
                    hash(auth.substring(7)).getBytes(StandardCharsets.US_ASCII),row.tokenHash.getBytes(StandardCharsets.US_ASCII))) throw denied();
            var bytes=exchange.getRequestBody().readNBytes(EvidenceProtocol.LIMIT+1);
            if(bytes.length>EvidenceProtocol.LIMIT) throw new Rejected(413,"过长");
            var event=cmd.json.readTree(bytes).path("statusUpdate");
            if(!row.taskId.equals(event.path("taskId").asText()) || !event.path("status").has("state")) throw denied();
            cmd.transaction(()->{
                String fingerprint=hash(row.id+":"+hash(cmd.encode(event))).substring(0,36);
                if(db.db.update("insert ignore into pm_collab_receipt values('callback',?,?)",fingerprint,cmd.now())==1)
                    db.db.update("update pm_collab_watch set next_at=least(next_at,?) where id=? and status='ACTIVE'",cmd.now(),row.id);
                return null;
            });
            code=204;
        } catch(Rejected ex) { code=ex.status==413?413:401; }
        catch(RuntimeException ex) { code=400; }
        exchange.sendResponseHeaders(code,-1);
        exchange.close();
    }

    @Scheduled(fixedDelay=5000)
    public void sweep() {
        if(!cmd.switches.enabled() || !cmd.switches.a2a()) return;
        for(var w:db.list(Watch.class,"select * from pm_collab_watch where status='ACTIVE' and next_at<=? order by next_at limit 100",cmd.now())) {
            if(db.db.update("update pm_collab_watch set next_at=? where id=? and status='ACTIVE' and next_at<=?",
                    cmd.now().plusSeconds(45),w.id,cmd.now())!=1) continue;
            var a=db.attempt(w.attemptId,false);
            var i=db.item(a.itemId(),false);
            if(a.terminal()) {
                db.db.update("update pm_collab_watch set status='DONE' where id=?",w.id);
                continue;
            }
            try {
                if(db.count("select count(*) from pm_collab_peer where id=? and version=? and enabled",w.peerId,w.peerVersion)!=1) throw denied();
                peers.refresh(Subject.human(w.actor),i,a,w.peerId,w.taskId);
                db.db.update("update pm_collab_watch set failures=0,next_at=? where id=? and status='ACTIVE'",
                        cmd.now().plusSeconds(30),w.id);
            } catch(Exception ex) {
                if(ex instanceof InterruptedException) Thread.currentThread().interrupt();
                boolean manual=w.failures>=4 || ex instanceof Rejected;
                int updated=db.db.update("update pm_collab_watch set failures=failures+1,status=?,next_at=? where id=? and status='ACTIVE'",
                        manual?"MANUAL":"ACTIVE",cmd.now().plusSeconds(30),w.id);
                if(manual && updated==1) {
                    cmd.audit(id(),i.teamId(),i.id(),"peer/"+w.peerId,"RECONCILE",w.id,i.version(),"MANUAL");
                    cmd.publish("REMOTE_CONFLICT",i,"scheduler",id(),Map.of("attemptId",a.id()),w.id);
                }
            }
        }
    }
}
