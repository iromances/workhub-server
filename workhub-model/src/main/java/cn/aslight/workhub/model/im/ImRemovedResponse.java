package cn.aslight.workhub.model.im;

/** 删除同步的返回（REQ-f28567e3，Design 3.2）：{removed:true}。本来就没有绑定、或已经删除同步过，也返回 true。 */
public record ImRemovedResponse(boolean removed) {
}
