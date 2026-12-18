package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.integration.wecom.WecomContactClient;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.WecomLinkResponse;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 按手机号或邮箱解析企业微信 userid。企微对查询出错有封禁规则（超过企业人数 20% 时当天不可调用），
 * 入参先在本地校验格式；匹配顺序为手机号、企业邮箱、个人邮箱，未匹配不是错误。
 */
@Service
public class WecomUserLinkService {

    /** 专用分组优先；没有配置时沿用企微审批同步已配置的凭据，避免同一份企微应用密钥存两处。 */
    private static final List<String> CONFIG_GROUPS = List.of("wecom.contact", "wecom.approval");
    private static final int ENTERPRISE_MAILBOX = 1;
    private static final int PERSONAL_MAILBOX = 2;
    private static final Pattern MOBILE_PATTERN = Pattern.compile("\\+?[0-9]{5,32}");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final String NOT_CONFIGURED = "未配置企微通讯录凭据：请在系统配置的 wecom.contact 或 wecom.approval 分组配置 corpId（文本）"
            + "和 secret（敏感值），密钥所在的应用须具有成员查看权限";

    private final SysConfigService settings;
    private final WecomContactClient client;
    private final SysUserMapper userMapper;

    public WecomUserLinkService(SysConfigService settings, WecomContactClient client, SysUserMapper userMapper) {
        this.settings = settings;
        this.client = client;
        this.userMapper = userMapper;
    }

    /** userId 为正在编辑的账号，占用校验时排除自身；只读，不写库。 */
    public WecomLinkResponse resolve(Long userId, String mobile, String email) {
        String normalizedMobile = normalizeMobile(mobile);
        String normalizedEmail = normalizeEmail(email);
        if (normalizedMobile == null && normalizedEmail == null) {
            return WecomLinkResponse.skipped("未填写手机号或邮箱，无法匹配企业微信用户");
        }
        String userid = findUserid(credential(), normalizedMobile, normalizedEmail);
        if (userid == null) {
            return WecomLinkResponse.notFound();
        }
        requireAvailable(userid, userId);
        return WecomLinkResponse.linked(userid);
    }

    /** 与唯一键 uk_sys_user_wecom_userid 一致，占用检查不排除已删除账号；userId 为正在保存的账号，用于排除自身。 */
    public void requireAvailable(String wecomUserid, Long userId) {
        if (wecomUserid == null) {
            return;
        }
        SysUserEntity owner = userMapper.findByWecomUserid(wecomUserid);
        if (owner != null && !owner.getId().equals(userId)) {
            throw new IllegalArgumentException("企业微信用户 " + wecomUserid + " 已关联账号 " + owner.getUserName());
        }
    }

    private String findUserid(Credential credential, String mobile, String email) {
        if (mobile != null) {
            String userid = client.useridByMobile(credential.corpId(), credential.secret(), mobile);
            if (userid != null) {
                return userid;
            }
        }
        if (email == null) {
            return null;
        }
        String userid = client.useridByEmail(credential.corpId(), credential.secret(), email, ENTERPRISE_MAILBOX);
        return userid != null ? userid : client.useridByEmail(credential.corpId(), credential.secret(), email, PERSONAL_MAILBOX);
    }

    /** 凭据只从已启用的系统配置读取，密钥必须是加密类型；按分组顺序取第一套完整的，都缺失才按未配置提示。 */
    public Credential credential() {
        Credential credential = findCredential();
        if (credential == null) {
            throw new IllegalArgumentException(NOT_CONFIGURED);
        }
        return credential;
    }

    /** 与 {@link #credential()} 同样的读取顺序，未配置时返回 null，供通讯录同步和扫码登录判断能否启用。 */
    public Credential findCredential() {
        for (String group : CONFIG_GROUPS) {
            Credential credential = readCredential(group);
            if (credential != null) {
                return credential;
            }
        }
        return null;
    }

    /** 该分组缺企业ID、密钥不是加密类型或未启用，都视为这个分组没有配置。 */
    private Credential readCredential(String group) {
        String corpId = settings.findPlainValue(group, "corpId");
        if (corpId == null || corpId.isBlank()) {
            return null;
        }
        try {
            return new Credential(corpId.trim(), settings.requireSecretValue(group, "secret"));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String normalizeMobile(String mobile) {
        String value = trimToNull(mobile);
        if (value != null && !MOBILE_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("手机号格式不正确，无法匹配企业微信用户");
        }
        return value;
    }

    private static String normalizeEmail(String email) {
        String value = trimToNull(email);
        if (value != null && !EMAIL_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("邮箱格式不正确，无法匹配企业微信用户");
        }
        return value;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public record Credential(String corpId, String secret) {
        @Override
        public String toString() {
            return "WecomContactCredential[redacted]";
        }
    }
}
