package cn.aslight.workhub.model.im;

/** 取消账号对应的返回（REQ-f28567e3，Design 3.4）：{removed:true}。removed 为 false 表示这个 IM 用户本来就没有对应。 */
public record ImIdentityUnbindResponse(boolean removed) {
}
