package cn.aslight.workhub.model.intake;

/** 账号与显示名。业务表里只存账号名，显示名每次从账号管理里取。 */
public record IntakeUserRef(String userName, String displayName) {
}
