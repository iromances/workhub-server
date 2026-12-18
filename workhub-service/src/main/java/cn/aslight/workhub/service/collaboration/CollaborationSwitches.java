package cn.aslight.workhub.service.collaboration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 不改变既有调度或连接。子阶段需显式开启，测试对端与生产目的地分别控制。 */
@Component
public record CollaborationSwitches(
        @Value("${workhub.collaboration.enabled:false}") boolean enabled,
        @Value("${workhub.collaboration.dispatch:false}") boolean dispatch,
        @Value("${workhub.collaboration.assistance:false}") boolean assistance,
        @Value("${workhub.collaboration.a2a:false}") boolean a2a,
        @Value("${workhub.collaboration.governance:false}") boolean governance) {
    public void requireEnabled() {
        if (!enabled) throw CollaborationRules.unavailable("协作能力尚未启用");
    }
}
