package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;

/**
 * 一条关联在清单里的样子（REQ-f28567e3 T-23a，Design 3.12）：接入平台的关联清单、Agent 接入管理页、数字员工设置页的接入区都用它。
 * 不带任何凭据：WorkHub 发给对方的关联凭据不落库，对方给的凭据只存密文，这里都不出现。
 * peerType 取 LOCAL、PLATFORM、EXTERNAL；status 取 ACTIVE、REVOKED；peerUsername 是对方 Agent 背后的人（WorkHub 账号名）；
 * createdAt 是这条关联第一次建立的时间，重新启用也不变。
 */
public record ImAgentLinkView(long linkId, String agentId, String peerType, String peerAgentId, String peerAgentName,
                              String peerEndpoint, String peerUsername, String status, String createdBy,
                              LocalDateTime createdAt, LocalDateTime updatedAt) {
}
