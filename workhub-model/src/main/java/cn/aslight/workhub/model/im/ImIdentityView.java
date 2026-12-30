package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;

/**
 * 平台用户与 WorkHub 账号的一条已对应（REQ-f28567e3，Design 3.4 的「账号对应」）。
 * source 取 CREATE（新建分身时建立）、ADMIN（管理员对应）、AUTO（自动）。账号停用或删除后 userDisplayName 为空，这条对应不再被解析命中。
 */
public record ImIdentityView(String platformUserId, String platformDisplayName, String platformEmail, String username,
                             String userDisplayName, String source, LocalDateTime boundAt) {
}
