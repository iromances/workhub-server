package cn.aslight.workhub.service.collaboration;

import java.io.IOException;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

/** 多实例共享的滚动窗口。锁只保护计数，从不在持锁事务中等待网络。 */
final class PeerTraffic {
    private final CollaborationCommands cmd;
    private final String peer;
    private record State(String teamId, boolean enabled, long version, int failures) {}
    private State state() {
        return cmd.store.one(State.class,"select team_id,enabled,version,failures from pm_collab_peer where id=? for update",peer);
    }
    PeerTraffic(CollaborationCommands cmd,String peer) {
        this.cmd=cmd;
        this.peer=peer;
    }

    @FunctionalInterface interface Request<T> { T send() throws IOException,InterruptedException; }

    <T> T call(boolean discovery, Request<T> request) throws IOException,InterruptedException {
        return call(discovery,false,request);
    }

    <T> T inbound(Request<T> request) throws IOException,InterruptedException {
        return call(false,true,request);
    }

    private <T> T call(boolean discovery, boolean inbound, Request<T> request) throws IOException,InterruptedException {
        var jdbc=cmd.store.db;
        var key=id();
        long deadline=System.nanoTime()+1_200_000_000L;
        State acquired;
        while(true) {
            acquired=cmd.transaction(()->{
                var row=state();
                if(row==null || !discovery && !row.enabled) throw denied();
                // 窗口按数据库时钟计算，各实例共用。间隔写成带引号的标准形式：MySQL 语义与不带引号时相同，H2 的 MySQL 模式也能解析。
                jdbc.update("""
                    delete from pm_collab_peer_slot where peer_id=? and
                    (started_at < utc_timestamp(6)-interval '20' second or
                     (busy=false and started_at <= utc_timestamp(6)-interval '1' second))
                    """,peer);
                if(cmd.store.count("select count(*) from pm_collab_peer_slot where peer_id=? and busy",peer)>=5)
                    throw new Rejected(429,"连接并发已满");
                if(cmd.store.count("select count(*) from pm_collab_peer_slot where peer_id=? and started_at>utc_timestamp(6)-interval '1' second",peer)>=10)
                    return null;
                jdbc.update("insert into pm_collab_peer_slot values(?,?,utc_timestamp(6),true)",key,peer);
                return row;
            });
            if(acquired!=null) break;
            if(System.nanoTime()>=deadline) throw new Rejected(429,"请稍后核对");
            Thread.sleep(50);
        }
        final var start=acquired;
        boolean ok=false;
        try {
            T response=request.send();
            ok=true;
            return response;
        } finally {
            final boolean success=ok;
            cmd.transaction(()->{
                var row=state();
                jdbc.update("update pm_collab_peer_slot set busy=false where id=?",key);
                if(!inbound && row!=null && row.enabled && row.version==start.version) {
                    if(!success && row.failures>=4) {
                        jdbc.update("""
                            update pm_collab_peer set enabled=false,review_required=true,failures=5,
                            verified_by=null,pending_card=null,pending_endpoint=null,version=version+1 where id=?
                            """,peer);
                        cmd.audit(id(),row.teamId,null,"scheduler","PEER_PAUSED",peer,row.version+1,"FIVE_FAILURES");
                    } else if(!success || !discovery)
                        jdbc.update("update pm_collab_peer set failures=? where id=?",success?0:row.failures+1,peer);
                }
                return null;
            });
        }
    }
}
