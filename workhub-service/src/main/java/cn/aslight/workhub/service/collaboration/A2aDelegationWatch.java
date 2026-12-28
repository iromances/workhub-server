package cn.aslight.workhub.service.collaboration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * REQ-79894896（T-12）：定时回查未结束的 A2A 委派，到达终态或需要输入时回报员工。
 * 逻辑都在 {@link A2aDelegations#sweep}，这里只负责周期；一轮里的失败不影响下一轮。不改 PeerCallbacks 与 pm_collab_watch。
 */
@Component
public class A2aDelegationWatch {
    private static final Logger log = LoggerFactory.getLogger(A2aDelegationWatch.class);
    private final A2aDelegations delegations;

    public A2aDelegationWatch(A2aDelegations delegations) { this.delegations = delegations; }

    @Scheduled(fixedDelay = 5000)
    public void sweep() {
        try {
            delegations.sweep();
        } catch (RuntimeException ex) {
            log.warn("A2A delegation sweep failed. errorType={}", ex.getClass().getSimpleName());
        }
    }
}
