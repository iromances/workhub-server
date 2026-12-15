package cn.aslight.workhub.model.system;

/**
 * 账号身份三元组（账号名、显示名、邮箱），用于把 git 提交作者对到 WorkHub 账号。
 */
public record UserIdentity(String userName,
                           String displayName,
                           String email) {
}
