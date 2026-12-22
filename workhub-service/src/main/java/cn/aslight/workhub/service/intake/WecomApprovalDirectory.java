package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.integration.wecom.WecomContactClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * REQ-c90e9b73：企微通讯录里应用可见范围内的成员与部门，供审批单按申请人 userid、提单部门 id 取显示名。
 * 成员表、部门表各拉一次，按凭据缓存 {@link #TTL_MILLIS}，凭据变化即失效。拉取失败按空目录处理并记一条告警，
 * 缓存期内不再试：取名只是锦上添花，审批单同步、预览和收录不能因为通讯录读不到而失败。
 * 不读本地镜像表 sys_wecom_member，也不触发通讯录同步（那会成批建号）。
 */
@Component
class WecomApprovalDirectory {
    static final long TTL_MILLIS = 10 * 60 * 1000;
    /** 提出人、部门两列的长度上限；企微的名字不会这么长，真超了就不采用，免得一张单让同步报错。 */
    private static final int MAX_NAME_LENGTH = 128;
    private static final Logger log = LoggerFactory.getLogger(WecomApprovalDirectory.class);

    private final WecomContactClient client;
    private final Clock clock;
    private byte[] credentialHash;
    private Directory cached;
    private long expiresAt;

    @Autowired
    WecomApprovalDirectory(WecomContactClient client) {
        this(client, Clock.systemUTC());
    }

    WecomApprovalDirectory(WecomContactClient client, Clock clock) {
        this.client = client;
        this.clock = clock;
    }

    /** 当前凭据对应的通讯录；没有缓存或已过期时重新拉取。 */
    synchronized Directory load(WecomApprovalAccess.Scope scope) {
        byte[] key = hash(scope.corpId() + "\0" + scope.secret());
        long now = clock.millis();
        if (cached != null && Arrays.equals(credentialHash, key) && now < expiresAt) {
            return cached;
        }
        try {
            cached = new Directory(users(scope), departments(scope));
        } catch (RuntimeException ex) {
            // 通讯录客户端把失败都转成了不含密钥的文案；其余异常只记类型，不记内容。
            log.warn("Wecom approval directory unavailable, applicant names stay unresolved: {}",
                    ex instanceof IllegalArgumentException ? ex.getMessage() : ex.getClass().getName());
            cached = Directory.EMPTY;
        }
        credentialHash = key;
        expiresAt = now + TTL_MILLIS;
        return cached;
    }

    /** userid → 姓名。已禁用、已退出的成员也带上：人离开了，名字仍然对。 */
    private Map<String, String> users(WecomApprovalAccess.Scope scope) {
        Map<String, String> users = new HashMap<>();
        for (WecomContactClient.Member member : client.members(scope.corpId(), scope.secret())) {
            if (usable(member.userid(), member.name())) {
                users.put(member.userid(), member.name().strip());
            }
        }
        return Map.copyOf(users);
    }

    /** 部门 id → 名称。键用企微给的数字的文本形式，与审批详情里 applyer.partyid 读出来的字符串一致。 */
    private Map<String, String> departments(WecomApprovalAccess.Scope scope) {
        Map<String, String> departments = new HashMap<>();
        for (WecomContactClient.Department department : client.departments(scope.corpId(), scope.secret())) {
            if (department.name() != null && !department.name().isBlank() && department.name().strip().length() <= MAX_NAME_LENGTH) {
                departments.put(String.valueOf(department.id()), department.name().strip());
            }
        }
        return Map.copyOf(departments);
    }

    private static boolean usable(String userid, String name) {
        return userid != null && !userid.isBlank() && name != null && !name.isBlank() && name.strip().length() <= MAX_NAME_LENGTH;
    }

    private static byte[] hash(String credential) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(credential.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法校验企微审批凭据", ex);
        }
    }

    /** 两张只读表：userid → 姓名，部门 id → 名称。 */
    record Directory(Map<String, String> users, Map<String, String> departments) {
        static final Directory EMPTY = new Directory(Map.of(), Map.of());

        String user(String userid) {
            return userid == null ? null : users.get(userid);
        }

        String department(String partyid) {
            return partyid == null ? null : departments.get(partyid);
        }
    }
}
