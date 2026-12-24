package cn.aslight.workhub.model.im;

/**
 * 分身所在的群（REQ-f28567e3）。取自平台 /me 的 currentGroups；平台调不通时群名为空或整个列表为空。
 */
public record ImGroupView(String id, String name) {
}
