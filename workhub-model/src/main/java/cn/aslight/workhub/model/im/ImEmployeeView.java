package cn.aslight.workhub.model.im;

/**
 * 可用员工清单里的一项（REQ-f28567e3，Design 3.2）。online 以 45 秒内有心跳为准；shared 是「开放到 IM」的公共数字员工；
 * 没有绑定（或绑定已随删除同步作废）时 imAgentId、imAgentName、runMode 为空；canBind 是「未绑定且启用」。
 */
public record ImEmployeeView(String workhubAgentId, String name, String description, String position, String ownerDisplayName,
                             boolean enabled, boolean online, boolean shared, String imAgentId, String imAgentName,
                             String runMode, boolean canBind, String model) {
}
