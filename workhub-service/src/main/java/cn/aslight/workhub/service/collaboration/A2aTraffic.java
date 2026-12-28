package cn.aslight.workhub.service.collaboration;

import org.springframework.stereotype.Component;

/** REQ-79894896：对外入口按凭据计的滚动窗口，多实例共享，做法同 {@link PeerTraffic}。锁只保护计数，从不在持锁事务中等待。 */
@Component
public class A2aTraffic {
    static final int BUSY_LIMIT = 5;
    static final int RATE_LIMIT = 10;
    private final CollaborationCommands cmd;

    public A2aTraffic(CollaborationCommands cmd) {
        this.cmd = cmd;
    }

    /** 一次已占用的名额；请求离开入口时归还。 */
    public final class Ticket implements AutoCloseable {
        private final String id;
        private boolean released;

        private Ticket(String id) { this.id = id; }

        @Override public synchronized void close() {
            if (released) return;
            released = true;
            cmd.transaction(() -> {
                cmd.store.db.update("update pm_a2a_slot set busy=false where id=?", id);
                return null;
            });
        }
    }

    /** 占一个名额：凭据同时最多 5 个请求，每秒最多 10 个。超出并发立即 429，超出速率最多等 1.2 秒。 */
    public Ticket enter(String credentialId) {
        long deadline = System.nanoTime() + 1_200_000_000L;
        while (true) {
            String key = A2aSupport.id();
            Boolean acquired = cmd.transaction(() -> {
                // 时间取数据库的 UTC 时钟，多实例口径一致。区间用标准写法，MySQL 与测试用的 H2 都能执行。
                cmd.store.db.update("""
                    delete from pm_a2a_slot where credential_id=? and
                    (started_at < utc_timestamp(6) - INTERVAL '20' SECOND or
                     (busy=false and started_at <= utc_timestamp(6) - INTERVAL '1' SECOND))
                    """, credentialId);
                if (cmd.store.count("select count(*) from pm_a2a_slot where credential_id=? and busy", credentialId) >= BUSY_LIMIT)
                    throw A2aProtocol.rateLimited();
                if (cmd.store.count("select count(*) from pm_a2a_slot where credential_id=? and started_at > utc_timestamp(6) - INTERVAL '1' SECOND",
                        credentialId) >= RATE_LIMIT) return null;
                cmd.store.db.update("insert into pm_a2a_slot values(?,?,utc_timestamp(6),true)", key, credentialId);
                return Boolean.TRUE;
            });
            if (acquired != null) return new Ticket(key);
            if (System.nanoTime() >= deadline) throw A2aProtocol.rateLimited();
            try {
                Thread.sleep(50);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw A2aProtocol.rateLimited();
            }
        }
    }
}
