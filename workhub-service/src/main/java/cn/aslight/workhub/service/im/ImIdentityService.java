package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.im.ImIdentityMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.im.ImIdentityEntity;
import cn.aslight.workhub.model.im.ImIdentityView;
import cn.aslight.workhub.model.im.ImUnmappedIdentityView;
import cn.aslight.workhub.model.im.ImUnmappedSender;
import cn.aslight.workhub.model.system.UserIdentity;
import cn.aslight.workhub.service.im.ImAgentClient.ImActor;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 平台用户与 WorkHub 账号的对应（REQ-f28567e3 T-04）：发起人解析，以及对应的建立、取消和两张清单。
 *
 * <p>解析按 Design 3.6「发起人解析」的三条规则依次匹配，命中即止；账号停用或删除一律算没对应上。
 * 返回给调用方的一定是库里的账号名，不是接入平台传来的标识。
 * 任何接口和页面都不自动建立对应，第一版只支持管理员对应（新建分身时由系统建立的除外）。
 */
@Service
public class ImIdentityService {

    public static final String PERMISSION = "agent:integration:manage";
    /** 审计里的对象类型。 */
    static final String AUDIT_TARGET_TYPE = "AGENT_INTEGRATION_IDENTITY";
    /** pm_agent_integration_identity.platform_user_id 与 username 的列宽。 */
    private static final int MAX_PLATFORM_USER_ID_LENGTH = 128;
    private static final int MAX_USERNAME_LENGTH = 64;
    private static final Set<String> SOURCES = Set.of(
            ImIdentityEntity.SOURCE_CREATE, ImIdentityEntity.SOURCE_ADMIN, ImIdentityEntity.SOURCE_AUTO);

    /** 命中的解析规则。 */
    public static final String RULE_IDENTITY = "IDENTITY";
    public static final String RULE_EMAIL = "EMAIL";
    public static final String RULE_USERNAME = "USERNAME";

    private final ImIdentityMapper identityMapper;
    private final UserMapper userMapper;
    private final AgentImTaskMapper taskMapper;
    private final SystemAuditService auditService;

    public ImIdentityService(ImIdentityMapper identityMapper,
                             UserMapper userMapper,
                             AgentImTaskMapper taskMapper,
                             SystemAuditService auditService) {
        this.identityMapper = identityMapper;
        this.userMapper = userMapper;
        this.taskMapper = taskMapper;
        this.auditService = auditService;
    }

    /** 发起人：平台任务 trigger.sender 的标识和显示名，外加报文里可能带的邮箱（EXT-05，平台目前不返回）。 */
    public record Sender(String imUserId, String displayName, String email) {

        public static Sender of(ImActor actor, String email) {
            return actor == null ? new Sender(null, null, email) : new Sender(actor.id(), actor.displayName(), email);
        }
    }

    /** 解析结果。rule 是命中的规则（RULE_IDENTITY、RULE_EMAIL、RULE_USERNAME）；没对应上时 user 为 null、rule 也为 null。 */
    public record Resolution(String imUserId, String rule, UserIdentity user) {

        public boolean matched() {
            return user != null;
        }
    }

    /** 该平台用户或该账号已经对应过。接口层按 HTTP 409 返回（Design 3.4）。 */
    public static final class AlreadyMappedException extends RuntimeException {
        private final String imUserId;
        private final String username;

        public AlreadyMappedException(String message, String imUserId, String username) {
            super(message);
            this.imUserId = imUserId;
            this.username = username;
        }

        public String imUserId() {
            return imUserId;
        }

        public String username() {
            return username;
        }
    }

    // ================= 发起人解析 =================

    /**
     * 把平台任务里的发起人对到 WorkHub 账号（Design 3.6「发起人解析」），三条规则依次匹配，命中即止。
     *
     * <ol>
     *   <li>平台标识在 pm_agent_integration_identity 里有对应，且账号启用。有对应但账号停用或已删除时直接算没对应上，不再往下按邮箱或用户名去找：
     *       管理员或新建分身时做的对应是明确的决定，不能因为那个账号停用就换成别的账号。</li>
     *   <li>带邮箱时，与 sys_user.email 相等且账号启用，并且这样的账号恰好一个（邮箱列不唯一，查出不只一个就不认）。</li>
     *   <li>平台标识与 sys_user.username 完全相等且账号启用。</li>
     * </ol>
     *
     * 没对应上时返回的 {@code matched()} 为 false，调用方不运行，并把这个标识留在「待对应」清单里（任务上不写 requester_username）。
     */
    public Resolution resolve(Sender sender) {
        if (sender == null || !StringUtils.hasText(sender.imUserId())) {
            return new Resolution(sender == null ? null : sender.imUserId(), null, null);
        }
        String imUserId = sender.imUserId();
        ImIdentityEntity identity = identityMapper.findByImUserId(imUserId);
        if (identity != null) {
            UserIdentity user = userMapper.findActiveByUserName(identity.getUsername());
            return user == null
                    ? new Resolution(imUserId, null, null)
                    : new Resolution(imUserId, RULE_IDENTITY, user);
        }
        if (StringUtils.hasText(sender.email())) {
            List<UserIdentity> users = userMapper.findActiveByEmail(sender.email().strip());
            if (users.size() == 1) {
                return new Resolution(imUserId, RULE_EMAIL, users.get(0));
            }
        }
        UserIdentity sameName = userMapper.findActiveByUserName(imUserId);
        return sameName == null
                ? new Resolution(imUserId, null, null)
                : new Resolution(imUserId, RULE_USERNAME, sameName);
    }

    // ================= 对应的建立与取消 =================

    /**
     * 管理员在 Agent 接入管理里做对应：source 记 ADMIN。平台显示名和邮箱取这个标识在任务里用过的，没出现过就留空。
     * 账号必须存在且启用，否则抛 IllegalArgumentException（接口层按 400 返回）。
     */
    @Transactional
    public ImIdentityView bindByAdmin(String imUserId, String username, String operator, String ip) {
        ImUnmappedSender known = taskMapper.listUnmappedSenders().stream()
                .filter(sender -> imUserId != null && imUserId.equals(sender.platformUserId()))
                .findFirst()
                .orElse(null);
        return bind(new Sender(imUserId, known == null ? null : known.platformDisplayName(),
                known == null ? null : known.platformEmail()),
                username, ImIdentityEntity.SOURCE_ADMIN, operator, ip);
    }

    /**
     * 建立一条对应：一个平台标识只对应一个账号，一个账号也只对应一个平台标识。
     * source 取 CREATE（新建分身时由系统建立）或 ADMIN；operator 记在 bound_by 和审计里。
     *
     * @throws IllegalArgumentException    平台标识或账号为空、超过列宽，或账号不存在、已停用
     * @throws AlreadyMappedException      这个平台用户或这个账号已经对应过
     */
    @Transactional
    public ImIdentityView bind(Sender sender, String username, String source, String operator, String ip) {
        if (sender == null) {
            throw new IllegalArgumentException("平台用户标识不能为空");
        }
        String imUserId = requireText(sender.imUserId(), "平台用户标识不能为空");
        if (imUserId.length() > MAX_PLATFORM_USER_ID_LENGTH) {
            throw new IllegalArgumentException("平台用户标识不能超过 " + MAX_PLATFORM_USER_ID_LENGTH + " 个字符");
        }
        String requested = requireText(username, "WorkHub 账号不能为空");
        if (requested.length() > MAX_USERNAME_LENGTH) {
            throw new IllegalArgumentException("WorkHub 账号不能超过 " + MAX_USERNAME_LENGTH + " 个字符");
        }
        if (source == null || !SOURCES.contains(source)) {
            throw new IllegalArgumentException("未知的对应来源：" + source);
        }
        // 用库里的账号名建立对应：MySQL 下账号名不区分大小写，这里查到的才是真正的写法
        UserIdentity user = userMapper.findActiveByUserName(requested);
        if (user == null) {
            throw new IllegalArgumentException("WorkHub 账号不存在或已停用：" + requested);
        }
        requireNotMapped(imUserId, user.userName());

        // bound_at 是 DATETIME(6)：先截到微秒，建立时返回的时间才和库里读出来的一致
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        ImIdentityEntity entity = new ImIdentityEntity();
        entity.setImUserId(imUserId);
        entity.setImDisplayName(trimToNull(sender.displayName()));
        entity.setImEmail(trimToNull(sender.email()));
        entity.setUsername(user.userName());
        entity.setSource(source);
        entity.setBoundBy(trimToNull(operator));
        entity.setBoundAt(now);
        try {
            identityMapper.insert(entity);
        } catch (DuplicateKeyException concurrent) {
            // 两个人同时做对应：前面的检查都还没看到对方的那一行，由唯一索引挡住后一个
            throw new AlreadyMappedException("这个平台用户或该账号刚刚被对应，请刷新后核对", imUserId, user.userName());
        }
        audit(operator, "CREATE", imUserId, null, describe(entity), ip);
        return toView(entity, user);
    }

    /** 取消对应。返回是否删掉了记录；本来就没有对应时返回 false，不报错。 */
    @Transactional
    public boolean unbind(String imUserId, String operator, String ip) {
        ImIdentityEntity existing = identityMapper.findByImUserId(requireText(imUserId, "平台用户标识不能为空"));
        if (existing == null || identityMapper.deleteByImUserId(existing.getImUserId()) == 0) {
            return false;
        }
        audit(operator, "DELETE", existing.getImUserId(), describe(existing), null, ip);
        return true;
    }

    // ================= 清单 =================

    /** 全部已建立的对应，最近建立的在前。账号停用或删除后 userDisplayName 为空。 */
    public List<ImIdentityView> listBound() {
        return identityMapper.findAll().stream()
                .map(identity -> toView(identity, userMapper.findActiveByUserName(identity.getUsername())))
                .toList();
    }

    /**
     * 待对应的平台用户：pm_agent_integration_task 里出现过、现在仍然解析不出账号的发起人，最近出现的在前。
     * 汇总取自没解析出账号的任务；之后管理员做了对应、或账号重新启用的，当场能解析出来，就不列了。
     */
    public List<ImUnmappedIdentityView> listUnmapped() {
        List<ImUnmappedIdentityView> unmapped = new ArrayList<>();
        for (ImUnmappedSender sender : taskMapper.listUnmappedSenders()) {
            if (resolve(new Sender(sender.platformUserId(), sender.platformDisplayName(), sender.platformEmail())).matched()) {
                continue;
            }
            unmapped.add(new ImUnmappedIdentityView(sender.platformUserId(), sender.platformDisplayName(),
                    sender.lastSeenAt(), sender.taskCount()));
        }
        return List.copyOf(unmapped);
    }

    // ================= 内部 =================

    private void requireNotMapped(String imUserId, String username) {
        ImIdentityEntity byImUser = identityMapper.findByImUserId(imUserId);
        if (byImUser != null) {
            throw new AlreadyMappedException("平台用户 " + imUserId + " 已经对应账号 " + byImUser.getUsername() + "，请先取消原对应",
                    imUserId, username);
        }
        ImIdentityEntity byAccount = identityMapper.findByUsername(username);
        if (byAccount != null) {
            throw new AlreadyMappedException("账号 " + username + " 已经对应平台用户 " + byAccount.getImUserId() + "，请先取消原对应",
                    imUserId, username);
        }
    }

    private void audit(String operator, String action, String imUserId, String before, String after, String ip) {
        auditService.operation(operator, PERMISSION, action, AUDIT_TARGET_TYPE, imUserId, before, after, "SUCCESS", null, ip);
    }

    private static String describe(ImIdentityEntity entity) {
        return "平台用户 " + entity.getImUserId() + " 对应账号 " + entity.getUsername() + "（来源 " + entity.getSource() + "）";
    }

    private static ImIdentityView toView(ImIdentityEntity entity, UserIdentity user) {
        return new ImIdentityView(entity.getImUserId(), entity.getImDisplayName(), entity.getImEmail(), entity.getUsername(),
                user == null ? null : user.displayName(), entity.getSource(), entity.getBoundAt());
    }

    private static String requireText(String value, String message) {
        String text = value == null ? "" : value.strip();
        if (text.isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        return text;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
