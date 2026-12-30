package cn.aslight.workhub.security;

import java.util.concurrent.Semaphore;

/** REQ-79894896：对外入口的一个并发名额。阻塞等待期间先归还名额，入口不被等待中的请求占满；归还只生效一次。 */
public final class A2aPermit implements AutoCloseable {
    public static final String ATTRIBUTE = "workhub.a2a.entry.permit";
    private final Semaphore entry;
    private boolean held = true;

    A2aPermit(Semaphore entry) {
        this.entry = entry;
    }

    @Override public synchronized void close() {
        if (!held) return;
        held = false;
        entry.release();
    }
}
