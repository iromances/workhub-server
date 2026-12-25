package cn.aslight.workhub.model.ai;

/** 删除个人 AI 密钥的结果：fallbackCount 是删除后改回公共密钥的私有员工数（归属人为本人的私有员工）。 */
public record AiPersonalKeyDeleteResponse(long fallbackCount) {
}
