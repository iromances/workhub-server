package cn.aslight.workhub.model.system;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 系统用户响应。position、departmentNames、wecomActive 来自企微通讯录镜像：账号没有关联企微或还没同步到时为空和 NONE，
 * 关联的成员在职为 ACTIVE，最近一轮同步没有返回为 LEFT。
 */
public record SysUserResponse(Long id,
                              String userName,
                              String displayName,
                              String email,
                              String mobile,
                              String wecomUserid,
                              String avatarUrl,
                              String status,
                              Boolean mustChangePassword,
                              Integer loginFailCount,
                              LocalDateTime lockedUntil,
                              LocalDateTime lastLoginAt,
                              String lastLoginIp,
                              List<String> roleCodes,
                              LocalDateTime createdAt,
                              LocalDateTime updatedAt,
                              String position,
                              List<String> departmentNames,
                              String wecomActive) {
}
