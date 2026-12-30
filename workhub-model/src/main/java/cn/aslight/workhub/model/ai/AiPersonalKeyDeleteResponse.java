package cn.aslight.workhub.model.ai;

/** 删除个人 AI 密钥的结果：affectedCount 是归属人为本人的私有员工数，删除后他们在 ZCode 通道无法执行，直到重新登记。 */
public record AiPersonalKeyDeleteResponse(long affectedCount) {
}
