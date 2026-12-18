package cn.aslight.workhub.model.system;

/**
 * 企微 userid 解析结果。status 取 LINKED（已匹配）、NOT_FOUND（未匹配到成员）、SKIPPED（手机号和邮箱都为空）；
 * 未配置、无权限、占用冲突等属于请求错误，由接口直接返回 400 文案，不走本结果。
 */
public record WecomLinkResponse(String status, String userid, String message) {

    public static WecomLinkResponse linked(String userid) {
        return new WecomLinkResponse("LINKED", userid, null);
    }

    public static WecomLinkResponse notFound() {
        return new WecomLinkResponse("NOT_FOUND", null, "未找到匹配的企业微信成员，请核对手机号或邮箱");
    }

    public static WecomLinkResponse skipped(String message) {
        return new WecomLinkResponse("SKIPPED", null, message);
    }
}
