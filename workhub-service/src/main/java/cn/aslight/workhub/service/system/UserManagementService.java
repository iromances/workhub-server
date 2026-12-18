package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.dao.system.SysUserRoleMapper;
import cn.aslight.workhub.dao.system.WecomContactMapper;
import cn.aslight.workhub.model.system.SysPageResponse;
import cn.aslight.workhub.model.system.SysPasswordResetResponse;
import cn.aslight.workhub.model.system.SysRoleEntity;
import cn.aslight.workhub.model.system.SysUserCreateResponse;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.SysUserPasswordRequest;
import cn.aslight.workhub.model.system.SysUserResponse;
import cn.aslight.workhub.model.system.SysUserRoleCode;
import cn.aslight.workhub.model.system.SysUserRoleRequest;
import cn.aslight.workhub.model.system.SysUserSaveRequest;
import cn.aslight.workhub.model.system.SysUserStatusRequest;
import cn.aslight.workhub.model.system.WecomCandidateResponse;
import cn.aslight.workhub.model.system.WecomMemberDepartmentRow;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 系统用户管理服务。账号变更的审计在 before/after 快照里按行记录「字段=值」，供账号历史展示字段级前后值。
 */
@Service
public class UserManagementService {

    private static final String PINYIN_USER_NAME_PATTERN = "^[A-Za-z][A-Za-z0-9._-]*$";
    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int MAX_PAGE_SIZE = 100;
    private static final String EMPTY_VALUE = "空";

    /** 账号历史的追踪字段，顺序即快照的行序。变更比较用原始值，display 只负责快照里的展示文案。 */
    private static final List<AccountField> ACCOUNT_FIELDS = List.of(
            new AccountField("昵称", user -> user.getDisplayName(), Function.identity()),
            new AccountField("邮箱", user -> user.getEmail(), Function.identity()),
            new AccountField("手机号", user -> user.getMobile(), Function.identity()),
            new AccountField("企业微信用户 ID", user -> user.getWecomUserid(), Function.identity()),
            new AccountField("头像", user -> user.getAvatarUrl(), Function.identity()),
            new AccountField("状态", user -> user.getStatus(), UserManagementService::statusLabel)
    );

    private final SysUserMapper userMapper;
    private final SysRoleMapper roleMapper;
    private final SysUserRoleMapper userRoleMapper;
    private final WecomContactMapper wecomContactMapper;
    private final PasswordEncoder passwordEncoder;
    private final PasswordGenerator passwordGenerator;
    private final SystemAuditService auditService;
    private final WecomUserLinkService wecomUserLinkService;

    public UserManagementService(SysUserMapper userMapper,
                                 SysRoleMapper roleMapper,
                                 SysUserRoleMapper userRoleMapper,
                                 WecomContactMapper wecomContactMapper,
                                 PasswordEncoder passwordEncoder,
                                 PasswordGenerator passwordGenerator,
                                 SystemAuditService auditService,
                                 WecomUserLinkService wecomUserLinkService) {
        this.userMapper = userMapper;
        this.roleMapper = roleMapper;
        this.userRoleMapper = userRoleMapper;
        this.wecomContactMapper = wecomContactMapper;
        this.passwordEncoder = passwordEncoder;
        this.passwordGenerator = passwordGenerator;
        this.auditService = auditService;
        this.wecomUserLinkService = wecomUserLinkService;
    }

    /** 账号列表分页，按 id 升序；page 从 1 起，pageSize 越界时取边界值。角色编码和企微部门、职位按当前页各取一次。 */
    public SysPageResponse<SysUserResponse> list(String keyword, String status, boolean wecomUnlinked, int page, int pageSize) {
        String filteredKeyword = trim(keyword);
        String filteredStatus = trim(status);
        int size = Math.min(Math.max(pageSize, 1), MAX_PAGE_SIZE);
        int offset = (Math.max(page, 1) - 1) * size;
        long total = userMapper.count(filteredKeyword, filteredStatus, wecomUnlinked);
        List<SysUserEntity> users = userMapper.findPage(filteredKeyword, filteredStatus, wecomUnlinked, offset, size);
        if (users.isEmpty()) {
            return new SysPageResponse<>(total, List.of());
        }
        Map<Long, List<String>> roleCodes = roleCodesByUser(users.stream().map(SysUserEntity::getId).toList());
        Map<String, List<WecomMemberDepartmentRow>> wecomRows = wecomRowsByUserid(users);
        return new SysPageResponse<>(total, users.stream()
                .map(user -> toResponse(user, roleCodes.getOrDefault(user.getId(), List.of()),
                        wecomRows.getOrDefault(user.getWecomUserid(), List.of())))
                .toList());
    }

    /**
     * 可以关联到这个账号的企微成员：账号名等于成员 userid，或昵称与某个在职成员同名且该姓名只有一个在职成员。
     * 已关联的账号、内置管理员、重名或没有匹配时返回空列表。只读。
     */
    public List<WecomCandidateResponse> wecomCandidates(Long id) {
        SysUserEntity user = requireUser(id);
        if (user.getWecomUserid() != null || "admin".equals(user.getUserName())) {
            return List.of();
        }
        List<WecomMemberDepartmentRow> rows = wecomContactMapper.findActiveMemberWithDepartments(user.getUserName());
        if (rows.isEmpty()) {
            rows = wecomContactMapper.findActiveMembersByNameWithDepartments(user.getDisplayName());
        }
        Set<String> userids = rows.stream().map(WecomMemberDepartmentRow::getWecomUserid).collect(Collectors.toSet());
        return userids.size() == 1 ? List.of(toCandidate(rows)) : List.of();
    }

    @Transactional
    public SysUserCreateResponse create(SysUserSaveRequest request, String operator, String ip) {
        String userName = normalizeUserName(request.getUserName());
        if (userMapper.findByUserName(userName) != null) {
            throw new IllegalArgumentException("用户名已存在");
        }
        String oneTimePassword = passwordGenerator.generate();
        SysUserEntity entity = new SysUserEntity();
        entity.setUserName(userName);
        entity.setDisplayName(trimRequired(request.getDisplayName(), "展示名不能为空"));
        entity.setEmail(trim(request.getEmail()));
        entity.setMobile(trim(request.getMobile()));
        entity.setWecomUserid(trim(request.getWecomUserid()));
        entity.setAvatarUrl(trim(request.getAvatarUrl()));
        entity.setPasswordHash(passwordEncoder.encode(oneTimePassword));
        entity.setStatus(normalizeStatus(request.getStatus()));
        entity.setMustChangePassword(true);
        wecomUserLinkService.requireAvailable(entity.getWecomUserid(), null);
        try {
            userMapper.insert(entity);
        } catch (DuplicateKeyException ex) {
            throw duplicateKey(ex);
        }
        auditService.operation(operator, "system:user:manage", "CREATE", "SYS_USER", String.valueOf(entity.getId()),
                null, snapshot(read(entity), IntStream.range(0, ACCOUNT_FIELDS.size()).boxed().toList()),
                "SUCCESS", null, ip);
        return new SysUserCreateResponse(toResponse(entity), oneTimePassword);
    }

    /** 追踪字段都没有变化时不执行 UPDATE、不写审计。 */
    @Transactional
    public SysUserResponse update(Long id, SysUserSaveRequest request, String operator, String ip) {
        SysUserEntity existing = requireUser(id);
        List<FieldValue> before = read(existing);
        existing.setDisplayName(trimRequired(request.getDisplayName(), "展示名不能为空"));
        existing.setEmail(trim(request.getEmail()));
        existing.setMobile(trim(request.getMobile()));
        existing.setWecomUserid(trim(request.getWecomUserid()));
        existing.setAvatarUrl(trim(request.getAvatarUrl()));
        existing.setStatus(normalizeStatus(request.getStatus()));
        List<Integer> changed = changedFields(before, read(existing));
        if (changed.isEmpty()) {
            return toResponse(existing);
        }
        wecomUserLinkService.requireAvailable(existing.getWecomUserid(), id);
        try {
            userMapper.update(existing);
        } catch (DuplicateKeyException ex) {
            throw duplicateKey(ex);
        }
        auditService.operation(operator, "system:user:manage", "UPDATE", "SYS_USER", String.valueOf(id),
                snapshot(before, changed), snapshot(read(existing), changed), "SUCCESS", null, ip);
        return toResponse(requireUser(id));
    }

    @Transactional
    public SysUserResponse updateStatus(Long id, SysUserStatusRequest request, String operator, String ip) {
        SysUserEntity existing = requireUser(id);
        String status = normalizeStatus(request.getStatus());
        if (status.equals(existing.getStatus())) {
            return toResponse(existing);
        }
        if ("admin".equals(existing.getUserName()) && !"ACTIVE".equals(status)) {
            throw new IllegalArgumentException("不能停用内置管理员账号");
        }
        boolean superAdmin = roleCodesOf(id).stream().anyMatch("SUPER_ADMIN"::equals);
        if (!"ACTIVE".equals(status) && superAdmin && userRoleMapper.countOtherActiveSuperAdmins(id) == 0) {
            throw new IllegalArgumentException("不能停用最后一个超级管理员");
        }
        userMapper.updateStatus(id, status);
        auditService.operation(operator, "system:user:manage", "STATUS", "SYS_USER", String.valueOf(id),
                "状态=" + statusLabel(existing.getStatus()), "状态=" + statusLabel(status), "SUCCESS", null, ip);
        return toResponse(requireUser(id));
    }

    @Transactional
    public SysPasswordResetResponse resetPassword(Long id, String operator, String ip) {
        SysUserEntity existing = requireUser(id);
        String oneTimePassword = passwordGenerator.generate();
        userMapper.updatePassword(id, passwordEncoder.encode(oneTimePassword), true);
        auditService.operation(operator, "system:user:manage", "RESET_PASSWORD", "SYS_USER", String.valueOf(id),
                null, "重置账号密码 " + existing.getUserName(), "SUCCESS", null, ip);
        return new SysPasswordResetResponse(oneTimePassword);
    }

    /** 管理员为指定账号设置新密码：规则与本人改密一致，登录失败次数清零并解锁；审计不留密码。 */
    @Transactional
    public void changePassword(Long id, SysUserPasswordRequest request, String operator, String ip) {
        requireUser(id);
        String newPassword = request.getNewPassword();
        if (newPassword == null || newPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("新密码至少 " + MIN_PASSWORD_LENGTH + " 位");
        }
        boolean mustChangePassword = !Boolean.FALSE.equals(request.getMustChangePassword());
        userMapper.updatePassword(id, passwordEncoder.encode(newPassword), mustChangePassword);
        auditService.operation(operator, "system:user:manage", "UPDATE_PASSWORD", "SYS_USER", String.valueOf(id),
                null, "管理员修改账号密码", "SUCCESS", null, ip);
    }

    public List<Long> roleIds(Long id) {
        requireUser(id);
        return userRoleMapper.findRoleIdsByUserId(id);
    }

    /** 角色集合没有变化时不重写关系、不写审计。 */
    @Transactional
    public List<Long> updateRoles(Long id, SysUserRoleRequest request, String operator, String ip) {
        requireUser(id);
        List<Long> roleIds = request.getRoleIds().stream().distinct().toList();
        List<SysRoleEntity> targetRoles = new ArrayList<>();
        for (Long roleId : roleIds) {
            SysRoleEntity role = roleMapper.findById(roleId);
            if (role != null) {
                targetRoles.add(role);
            }
        }
        targetRoles.sort(Comparator.comparing(SysRoleEntity::getId));
        List<String> before = roleCodesOf(id);
        List<String> after = targetRoles.stream().map(SysRoleEntity::getRoleCode).toList();
        boolean removingLastSuperAdmin = before.contains("SUPER_ADMIN")
                && !after.contains("SUPER_ADMIN")
                && userRoleMapper.countOtherActiveSuperAdmins(id) == 0;
        if (removingLastSuperAdmin) {
            throw new IllegalArgumentException("不能移除最后一个超级管理员");
        }
        if (after.equals(before)) {
            return userRoleMapper.findRoleIdsByUserId(id);
        }
        userRoleMapper.deleteByUserId(id);
        if (!roleIds.isEmpty()) {
            userRoleMapper.insertUserRoles(id, roleIds);
        }
        auditService.operation(operator, "system:user:manage", "ASSIGN_ROLE", "SYS_USER", String.valueOf(id),
                "角色=" + roleText(before), "角色=" + roleText(after), "SUCCESS", null, ip);
        return userRoleMapper.findRoleIdsByUserId(id);
    }

    private SysUserEntity requireUser(Long id) {
        SysUserEntity entity = userMapper.findById(id);
        if (entity == null) {
            throw new IllegalArgumentException("账号不存在");
        }
        return entity;
    }

    /** 占用校验与写入之间的并发窗口由唯一键兜底；按唯一键名区分是企微 userid 还是用户名冲突。 */
    private static IllegalArgumentException duplicateKey(DuplicateKeyException ex) {
        boolean wecom = ex.getMessage() != null && ex.getMessage().contains("wecom_userid");
        return new IllegalArgumentException(wecom ? "企业微信用户已被其他账号关联，请刷新后重试" : "用户名已存在，请刷新后重试");
    }

    private Map<Long, List<String>> roleCodesByUser(List<Long> userIds) {
        Map<Long, List<String>> roleCodes = new HashMap<>();
        for (SysUserRoleCode row : userRoleMapper.findRoleCodesByUserIds(userIds)) {
            roleCodes.computeIfAbsent(row.userId(), ignored -> new ArrayList<>()).add(row.roleCode());
        }
        return roleCodes;
    }

    private List<String> roleCodesOf(Long userId) {
        return roleMapper.findByUserId(userId).stream().map(SysRoleEntity::getRoleCode).toList();
    }

    /** 当前页账号关联的企微成员行，按 userid 归组；没有关联或还没同步到的账号不在结果里。 */
    private Map<String, List<WecomMemberDepartmentRow>> wecomRowsByUserid(List<SysUserEntity> users) {
        List<String> userids = users.stream().map(SysUserEntity::getWecomUserid).filter(Objects::nonNull).toList();
        Map<String, List<WecomMemberDepartmentRow>> rows = new HashMap<>();
        if (userids.isEmpty()) {
            return rows;
        }
        for (WecomMemberDepartmentRow row : wecomContactMapper.findMembersWithDepartments(userids)) {
            rows.computeIfAbsent(row.getWecomUserid(), ignored -> new ArrayList<>()).add(row);
        }
        return rows;
    }

    private SysUserResponse toResponse(SysUserEntity entity) {
        List<String> roleCodes = entity.getId() == null ? List.of() : roleCodesOf(entity.getId());
        return toResponse(entity, roleCodes, List.of());
    }

    /** 企微部门、职位来自成员镜像行；账号没有关联企微或还没同步到时为空和 NONE。 */
    private SysUserResponse toResponse(SysUserEntity entity, List<String> roleCodes, List<WecomMemberDepartmentRow> wecomRows) {
        WecomMemberDepartmentRow member = wecomRows.isEmpty() ? null : wecomRows.getFirst();
        List<String> departmentNames = wecomRows.stream()
                .map(WecomMemberDepartmentRow::getDepartmentName)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        String wecomActive = member == null ? "NONE" : Boolean.TRUE.equals(member.getActive()) ? "ACTIVE" : "LEFT";
        return new SysUserResponse(
                entity.getId(),
                entity.getUserName(),
                entity.getDisplayName(),
                entity.getEmail(),
                entity.getMobile(),
                entity.getWecomUserid(),
                entity.getAvatarUrl(),
                entity.getStatus(),
                entity.getMustChangePassword(),
                entity.getLoginFailCount(),
                entity.getLockedUntil(),
                entity.getLastLoginAt(),
                entity.getLastLoginIp(),
                roleCodes,
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                member == null ? null : member.getPosition(),
                departmentNames,
                wecomActive
        );
    }

    private static WecomCandidateResponse toCandidate(List<WecomMemberDepartmentRow> rows) {
        WecomMemberDepartmentRow member = rows.getFirst();
        return new WecomCandidateResponse(member.getWecomUserid(), member.getName(), member.getPosition(),
                rows.stream().map(WecomMemberDepartmentRow::getDepartmentName).filter(Objects::nonNull).distinct().toList());
    }

    private static List<FieldValue> read(SysUserEntity user) {
        return ACCOUNT_FIELDS.stream().map(field -> new FieldValue(field, field.read().apply(user))).toList();
    }

    /** 返回取值发生变化的字段下标，顺序与 ACCOUNT_FIELDS 一致。 */
    private static List<Integer> changedFields(List<FieldValue> before, List<FieldValue> after) {
        return IntStream.range(0, before.size())
                .filter(index -> !Objects.equals(before.get(index).value(), after.get(index).value()))
                .boxed()
                .toList();
    }

    /** 快照每行一条「字段=值」，只列给定下标的字段；空值记为「空」，没有可写的行时返回 null。 */
    private static String snapshot(List<FieldValue> values, List<Integer> indexes) {
        if (indexes.isEmpty()) {
            return null;
        }
        List<String> lines = new ArrayList<>(indexes.size());
        for (Integer index : indexes) {
            FieldValue value = values.get(index);
            String raw = value.value();
            lines.add(value.field().label() + "=" + (raw == null ? EMPTY_VALUE : value.field().display().apply(raw)));
        }
        return String.join("\n", lines);
    }

    private static String roleText(List<String> roleCodes) {
        return roleCodes.isEmpty() ? EMPTY_VALUE : String.join(", ", roleCodes);
    }

    private static String statusLabel(String status) {
        return "ACTIVE".equals(status) ? "启用" : "停用";
    }

    private String normalizeStatus(String status) {
        String value = trim(status);
        return value == null ? "ACTIVE" : value;
    }

    private String normalizeUserName(String userName) {
        String trimmed = trimRequired(userName, "用户名不能为空");
        if (!trimmed.matches(PINYIN_USER_NAME_PATTERN)) {
            throw new IllegalArgumentException("用户名必须使用拼音或英文账号格式");
        }
        return trimmed;
    }

    private String trimRequired(String value, String message) {
        String trimmed = trim(value);
        if (trimmed == null) {
            throw new IllegalArgumentException(message);
        }
        return trimmed;
    }

    private String trim(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private record AccountField(String label, Function<SysUserEntity, String> read, Function<String, String> display) {
    }

    private record FieldValue(AccountField field, String value) {
    }
}
