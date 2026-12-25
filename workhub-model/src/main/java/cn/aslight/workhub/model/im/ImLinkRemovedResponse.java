package cn.aslight.workhub.model.im;

/** 解除关联的返回（REQ-f28567e3 T-23a，Design 3.12）：{linkId, removed}。幂等：这条关联已经解除过时 removed 为 false。 */
public record ImLinkRemovedResponse(long linkId, boolean removed) {
}
