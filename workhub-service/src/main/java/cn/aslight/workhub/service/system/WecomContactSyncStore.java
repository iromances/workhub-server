package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.dao.system.SysUserRoleMapper;
import cn.aslight.workhub.dao.system.WecomContactMapper;
import cn.aslight.workhub.model.system.SysUserEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * 企微通讯录同步计划的落库（REQ-1c3cc2f0）。一个计划在一个事务里写完：镜像表、自动建的账号、被停用的账号和对应审计，
 * 任一步失败整体回滚，不会出现半同步的状态。
 */
@Component
public class WecomContactSyncStore {

    static final String OPERATOR = "wecom-sync";
    private static final String PERMISSION = "system:user:manage";
    private static final String BUILT_IN_ADMIN = "admin";

    private final WecomContactMapper contactMapper;
    private final SysUserMapper userMapper;
    private final SysUserRoleMapper userRoleMapper;
    private final PasswordEncoder passwordEncoder;
    private final SystemAuditService auditService;

    public WecomContactSyncStore(WecomContactMapper contactMapper,
                                 SysUserMapper userMapper,
                                 SysUserRoleMapper userRoleMapper,
                                 PasswordEncoder passwordEncoder,
                                 SystemAuditService auditService) {
        this.contactMapper = contactMapper;
        this.userMapper = userMapper;
        this.userRoleMapper = userRoleMapper;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
    }

    /** 将被自动创建的账号，用户名已按规则生成并避开现有用户名。 */
    public record NewAccount(String userid, String name, String userName) {
    }

    /** 将被停用的账号。 */
    public record Disable(Long accountId, String userid) {
    }

    @Transactional
    public void apply(SyncPlan plan) {
        plan.newDepartments().forEach(contactMapper::insertDepartment);
        plan.changedDepartments().forEach(contactMapper::updateDepartment);
        plan.newMembers().forEach(contactMapper::insertMember);
        plan.changedMembers().forEach(contactMapper::updateMember);
        plan.linkChangedUserids().forEach(userid -> {
            contactMapper.deleteMemberDepartments(userid);
            List<Long> departmentIds = plan.links().getOrDefault(userid, List.of());
            if (!departmentIds.isEmpty()) {
                contactMapper.insertMemberDepartments(userid, departmentIds);
            }
        });
        if (!plan.leftUserids().isEmpty()) {
            contactMapper.markMembersLeft(plan.leftUserids());
        }
        String unusablePasswordHash = plan.toCreate().isEmpty() ? null : passwordEncoder.encode(UUID.randomUUID().toString());
        for (NewAccount account : plan.toCreate()) {
            createAccount(account, plan.defaultRoleId(), unusablePasswordHash);
        }
        if (!plan.disableGuarded()) {
            plan.toDisable().forEach(this::disableAccount);
        }
    }

    /** 密码是一个随手丢弃的随机串的哈希，密码登录必然失败；账号只能扫码登录，需要密码时由管理员用「修改密码」设置。 */
    private void createAccount(NewAccount account, Long defaultRoleId, String passwordHash) {
        if (userMapper.findByUserName(account.userName()) != null) {
            throw new IllegalStateException("同步建号时用户名已被占用：" + account.userName());
        }
        SysUserEntity entity = new SysUserEntity();
        entity.setUserName(account.userName());
        entity.setDisplayName(account.name());
        entity.setWecomUserid(account.userid());
        entity.setPasswordHash(passwordHash);
        entity.setStatus("ACTIVE");
        entity.setMustChangePassword(false);
        userMapper.insert(entity);
        if (defaultRoleId != null) {
            userRoleMapper.insertUserRoles(entity.getId(), List.of(defaultRoleId));
        }
        auditService.operation(OPERATOR, PERMISSION, "CREATE", "SYS_USER", String.valueOf(entity.getId()), null,
                "来源=企业微信通讯录同步\n昵称=" + account.name() + "\n企业微信用户 ID=" + account.userid() + "\n状态=启用",
                "SUCCESS", null, null);
    }

    /** 同步只会停用。写库前再核一次状态和身份，避免计划算出到落库之间账号被启用或改成内置管理员。 */
    private void disableAccount(Disable disable) {
        SysUserEntity account = userMapper.findById(disable.accountId());
        if (account == null || !"ACTIVE".equals(account.getStatus()) || BUILT_IN_ADMIN.equals(account.getUserName())) {
            return;
        }
        userMapper.updateStatus(account.getId(), "DISABLED");
        auditService.operation(OPERATOR, PERMISSION, "STATUS", "SYS_USER", String.valueOf(account.getId()),
                "状态=启用", "状态=停用", "SUCCESS", null, null);
    }
}
