package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 一条绑定的详情（REQ-f28567e3，Design 3.4「登录态接口的返回字段」）。online 以 45 秒内有心跳为准；
 * boundAt 是绑定建立的时间；groups 取自平台此刻的 /me，平台调不通时为空列表。
 */
public record ImBindingDetailView(String platformAgentId, String platformAgentName, String runMode, String status, boolean online,
                                  LocalDateTime lastHeartbeatAt, LocalDateTime boundAt, List<ImGroupView> groups) {
}
