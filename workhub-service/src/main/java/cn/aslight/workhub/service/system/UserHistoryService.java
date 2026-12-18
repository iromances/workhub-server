package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysAuditMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.model.system.SysPageResponse;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.SysUserHistoryResponse;
import cn.aslight.workhub.model.system.SysUserHistoryRow;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 账号历史：把登录日志与该账号的操作日志合并，按时间倒序分页，并把审计快照解析成字段级前后值。
 * 存量审计只在快照里存了一句描述，没有字段行时原样作为说明返回。
 */
@Service
public class UserHistoryService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final String TARGET_TYPE = "SYS_USER";
    private static final Set<String> CATEGORIES = Set.of("ALL", "LOGIN", "PROFILE", "STATUS", "ROLE", "PASSWORD", "OTHER");
    private static final List<String> PROFILE_ACTIONS = List.of("CREATE", "UPDATE", "UPDATE_PROFILE", "UPLOAD_AVATAR");
    private static final List<String> PASSWORD_ACTIONS = List.of("RESET_PASSWORD", "UPDATE_PASSWORD", "CHANGE_PASSWORD");
    private static final Map<String, String> TITLES = Map.ofEntries(
            Map.entry("LOGIN_SUCCESS", "登录成功"),
            Map.entry("LOGIN_FAILED", "登录失败"),
            Map.entry("CREATE", "创建账号"),
            Map.entry("UPDATE", "修改账号信息"),
            Map.entry("UPDATE_PROFILE", "修改昵称（本人）"),
            Map.entry("UPLOAD_AVATAR", "上传头像（本人）"),
            Map.entry("STATUS", "账号启停"),
            Map.entry("ASSIGN_ROLE", "角色变更"),
            Map.entry("RESET_PASSWORD", "重置密码"),
            Map.entry("UPDATE_PASSWORD", "管理员修改密码"),
            Map.entry("CHANGE_PASSWORD", "修改密码（本人）")
    );

    private final SysUserMapper userMapper;
    private final SysAuditMapper auditMapper;

    public UserHistoryService(SysUserMapper userMapper, SysAuditMapper auditMapper) {
        this.userMapper = userMapper;
        this.auditMapper = auditMapper;
    }

    /** category 取 ALL、LOGIN、PROFILE、STATUS、ROLE、PASSWORD、OTHER，缺省 ALL；page 从 1 起。 */
    public SysPageResponse<SysUserHistoryResponse> history(Long id, String category, int page, int pageSize) {
        SysUserEntity user = userMapper.findById(id);
        if (user == null) {
            throw new IllegalArgumentException("账号不存在");
        }
        String filter = normalizeCategory(category);
        int size = Math.min(Math.max(pageSize, 1), MAX_PAGE_SIZE);
        int offset = (Math.max(page, 1) - 1) * size;
        boolean includeLogin = "ALL".equals(filter) || "LOGIN".equals(filter);
        boolean includeOperation = !"LOGIN".equals(filter);
        String targetId = String.valueOf(id);
        long total = auditMapper.countUserHistory(user.getUserName(), targetId, includeLogin, includeOperation, filter);
        if (offset >= total) {
            return new SysPageResponse<>(total, List.of());
        }
        List<SysUserHistoryRow> rows = auditMapper.findUserHistory(user.getUserName(), targetId,
                includeLogin, includeOperation, filter, offset, size);
        return new SysPageResponse<>(total, rows.stream().map(UserHistoryService::toResponse).toList());
    }

    private static String normalizeCategory(String category) {
        String value = category == null ? "" : category.trim().toUpperCase();
        if (value.isEmpty()) {
            return "ALL";
        }
        if (!CATEGORIES.contains(value)) {
            throw new IllegalArgumentException("账号历史类型无效");
        }
        return value;
    }

    private static SysUserHistoryResponse toResponse(SysUserHistoryRow row) {
        String action = row.getAction();
        String category = categoryOf(row.getKind(), action);
        List<SysUserHistoryResponse.Change> changes = "LOGIN".equals(row.getKind())
                ? List.of()
                : pair(row.getBeforeSnapshot(), row.getAfterSnapshot());
        String description = row.getDetail();
        // 密码类记录只看标题即可：审计遮盖会把「密码」之后的说明打成 ***，展示出来反而是噪音。
        if (isBlank(description) && changes.isEmpty() && !"PASSWORD".equals(category)) {
            description = row.getAfterSnapshot();
        }
        return new SysUserHistoryResponse(category, action, TITLES.getOrDefault(action, action), changes,
                isBlank(description) ? null : description,
                row.getOperatorUserName(), row.getIp(), row.getUserAgent(), row.getOccurredAt());
    }

    private static String categoryOf(String kind, String action) {
        if ("LOGIN".equals(kind)) {
            return "LOGIN";
        }
        if (PROFILE_ACTIONS.contains(action)) {
            return "PROFILE";
        }
        if ("STATUS".equals(action)) {
            return "STATUS";
        }
        if ("ASSIGN_ROLE".equals(action)) {
            return "ROLE";
        }
        return PASSWORD_ACTIONS.contains(action) ? "PASSWORD" : "OTHER";
    }

    /** 快照每行一条「字段=值」，按字段名把前后值配对；任一快照里有不带等号的行就视为不可解析。 */
    private static List<SysUserHistoryResponse.Change> pair(String beforeSnapshot, String afterSnapshot) {
        if (isBlank(afterSnapshot)) {
            return List.of();
        }
        Map<String, String> before = parse(beforeSnapshot);
        Map<String, String> after = parse(afterSnapshot);
        if (before == null || after == null) {
            return List.of();
        }
        List<SysUserHistoryResponse.Change> changes = new ArrayList<>(after.size());
        for (Map.Entry<String, String> entry : after.entrySet()) {
            changes.add(new SysUserHistoryResponse.Change(entry.getKey(), before.get(entry.getKey()), entry.getValue()));
        }
        return changes;
    }

    /** 返回 null 表示快照不是字段行格式（存量描述）；字段名为空的行同样视为不可解析。 */
    private static Map<String, String> parse(String snapshot) {
        if (isBlank(snapshot)) {
            return new LinkedHashMap<>();
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : snapshot.split("\n", -1)) {
            int separator = line.indexOf('=');
            if (separator <= 0) {
                return null;
            }
            values.put(line.substring(0, separator), line.substring(separator + 1));
        }
        return values;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
