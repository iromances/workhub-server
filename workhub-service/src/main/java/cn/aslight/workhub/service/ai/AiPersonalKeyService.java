package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.dao.ai.AiPersonalKeyMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.ai.AiPersonalKeyDeleteResponse;
import cn.aslight.workhub.model.ai.AiPersonalKeyEntity;
import cn.aslight.workhub.model.ai.AiPersonalKeyResponse;
import cn.aslight.workhub.model.ai.AiPersonalKeyTestResponse;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * 个人 AI 密钥（REQ-d3447596）：读取、登记、替换、删除、验证与影响清单。登录即可，只操作本人的数据，与个人访问令牌一致。
 * 请求体里的明文只在本次请求内使用：库里只有密文与掩码，响应只有掩码，审计与日志里也只有掩码。
 * 归属人就是每个人自己：清单只列归属人为本人的私有员工，不含他人的员工。
 */
@Service
public class AiPersonalKeyService {
    /** 没有可用于验证密钥的接入配置。 */
    public static final String REASON_NOT_CONFIGURED = "AI_KEY_NOT_CONFIGURED";

    private static final String AUDIT_PERMISSION = "system:personal-config:view";
    private static final String AUDIT_TARGET = "AI_PERSONAL_KEY";
    /** 已保存的公共 AI 密钥的验证记录：对象类型与个人密钥分开，便于按对象回看。 */
    private static final String PUBLIC_AUDIT_TARGET = "AI_PUBLIC_KEY";

    private final AiPersonalKeyStore store;
    private final AiCredentialCryptoService crypto;
    private final AiKeyResolver resolver;
    private final AiKeyVerifier verifier;
    private final AiProviderConfigService providers;
    private final PermissionContextService permissions;
    private final SystemAuditService audit;
    private final ObjectMapper json;

    public AiPersonalKeyService(AiPersonalKeyStore store, AiCredentialCryptoService crypto, AiKeyResolver resolver,
                                AiKeyVerifier verifier, AiProviderConfigService providers,
                                PermissionContextService permissions, SystemAuditService audit, ObjectMapper json) {
        this.store = store;
        this.crypto = crypto;
        this.resolver = resolver;
        this.verifier = verifier;
        this.providers = providers;
        this.permissions = permissions;
        this.audit = audit;
        this.json = json;
    }

    /** 本人密钥的当前状态、公共 AI 密钥是否已填写及其掩码，以及名下私有员工与各自当前使用的密钥来源。 */
    public AiPersonalKeyResponse context(String userName) {
        var user = permissions.requireActiveUser(userName);
        var row = store.rowOf(user.getId());
        boolean configured = configured(row);
        String publicKey = resolver.publicKey();
        boolean publicKeyConfigured = publicKey != null;
        List<AiPersonalKeyResponse.PrivateKeyEmployee> employees = store.privateAgentsOf(user.getUserName()).stream()
                .map(agent -> new AiPersonalKeyResponse.PrivateKeyEmployee(agent.id(), agent.name(), agent.enabled(),
                        resolver.resolve(agent.agentType(), agent.ownerName(), channelOf(agent)).source()))
                .toList();
        return new AiPersonalKeyResponse(configured, configured ? row.getSecretMask() : null,
                configured ? row.getModifyTime() : null, row == null ? null : row.getLastUsedAt(),
                row == null || row.getVersion() == null ? 0 : row.getVersion(), publicKeyConfigured,
                publicKeyConfigured ? crypto.mask(publicKey) : null, employees);
    }

    /** 登记或替换：同一行复用，版本加一。 */
    @Transactional
    public AiPersonalKeyResponse save(String userName, String apiKey, String ip) {
        var user = permissions.requireActiveUser(userName);
        String operator = user.getUserName();
        String plain = normalize(apiKey);
        var existing = store.rowOf(user.getId());
        String encrypted = crypto.encrypt(plain);
        String mask = crypto.mask(plain);
        if (existing == null) {
            var created = store.insert(user.getId(), encrypted, mask, operator);
            audit(operator, "REGISTER", String.valueOf(created.getId()), null, "登记个人 AI 密钥 " + mask, "SUCCESS", null, ip);
        } else {
            String before = configured(existing) ? "版本 " + existing.getVersion() + " " + existing.getSecretMask() : "未登记";
            if (store.replaceSecret(existing.getId(), encrypted, mask, operator) != 1) throw new IllegalStateException("个人 AI 密钥状态已变化，请重试");
            audit(operator, configured(existing) ? "REPLACE" : "REGISTER", String.valueOf(existing.getId()), before,
                    "版本 " + (existing.getVersion() == null ? 1 : existing.getVersion() + 1) + " " + mask, "SUCCESS", null, ip);
        }
        return context(operator);
    }

    /** 删除：清空密文与掩码，行保留；名下的私有员工下一轮起在 ZCode 通道无法执行，直到重新登记。 */
    @Transactional
    public AiPersonalKeyDeleteResponse delete(String userName, String ip) {
        var user = permissions.requireActiveUser(userName);
        var existing = store.rowOf(user.getId());
        if (existing != null) {
            String before = configured(existing) ? "版本 " + existing.getVersion() + " " + existing.getSecretMask() : "未登记";
            if (store.clearSecret(existing.getId(), userName) > 0) {
                audit(userName, "DELETE", String.valueOf(existing.getId()), before, "已删除个人 AI 密钥", "SUCCESS", null, ip);
            }
        }
        return new AiPersonalKeyDeleteResponse(store.privateAgentsOf(user.getUserName()).size());
    }

    /** 验证草稿密钥：向 AIServer 发一条最小请求并返回状态码，不保存。 */
    public AiPersonalKeyTestResponse test(String userName, String apiKey, Long providerConfigId, String ip) {
        String operator = permissions.requireActiveUser(userName).getUserName();
        String plain = normalize(apiKey);
        return verifyAndAudit(operator, AUDIT_TARGET, "验证个人 AI 密钥 " + crypto.mask(plain), plain, providerConfigId, ip);
    }

    /**
     * 验证已保存的公共 AI 密钥（2026-12-26 用户要求「配置好的回显下」）：库里那把直接发最小请求，页面上不用重新粘贴，
     * 明文仍不出接口。能否使用由接口层按系统配置的编辑权限校验。
     */
    public AiPersonalKeyTestResponse testPublicKey(String userName, String ip) {
        String operator = permissions.requireActiveUser(userName).getUserName();
        String plain = resolver.publicKey();
        if (plain == null) throw new IllegalArgumentException(REASON_NOT_CONFIGURED + " 公共 AI 密钥尚未填写");
        return verifyAndAudit(operator, PUBLIC_AUDIT_TARGET, "验证公共 AI 密钥 " + crypto.mask(plain), plain, null, ip);
    }

    /** 发最小请求并记审计。target 是审计对象类型，summaryPrefix 形如「验证个人 AI 密钥 **********AbCd」。 */
    private AiPersonalKeyTestResponse verifyAndAudit(String operator, String target, String summaryPrefix, String plain,
                                                     Long providerConfigId, String ip) {
        AiKeyVerifier.Verification result;
        try {
            result = verifier.verify(providerConfigId, plain);
        } catch (IllegalArgumentException noTarget) {
            audit(operator, "TEST", target, null, null, summaryPrefix, "FAILURE", REASON_NOT_CONFIGURED, ip);
            throw new IllegalArgumentException(REASON_NOT_CONFIGURED + " " + noTarget.getMessage());
        }
        String summary = summaryPrefix + " provider=" + result.providerConfigId() + ", model=" + result.model()
                + ", http=" + (result.statusCode() == null ? "unreachable" : result.statusCode());
        audit(operator, "TEST", target, null, null, summary, result.ok() ? "SUCCESS" : "FAILURE",
                result.ok() ? null : messageOf(result), ip);
        return new AiPersonalKeyTestResponse(result.ok(), result.statusCode(), result.providerName(), result.model(),
                result.durationMs(), messageOf(result));
    }

    private static boolean configured(AiPersonalKeyEntity row) {
        return row != null && row.getSecretEncrypted() != null && !row.getSecretEncrypted().isBlank();
    }

    private static String normalize(String apiKey) {
        String plain = apiKey == null ? "" : apiKey.trim();
        if (plain.isEmpty()) throw new IllegalArgumentException("AIServer Key 不能为空");
        if (plain.length() > 512) throw new IllegalArgumentException("AIServer Key 超过 512 字符上限");
        if (plain.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            throw new IllegalArgumentException("AIServer Key 不能包含空白或控制字符");
        }
        return plain;
    }

    /** 员工所用接入的通道，决定它用哪一路密钥；接入停用或配置读不出时按 API 通道说明。 */
    private String channelOf(AiPersonalKeyMapper.OwnedAgent agent) {
        try {
            var configuration = json.readValue(agent.configurationJson(), AgentConfiguration.class);
            var provider = providers.getEnabledById(configuration.providerConfigId());
            if (!"CLI".equalsIgnoreCase(provider.getChannelType())) return AiKeyResolver.CHANNEL_API;
            return AiCliType.is(provider, "ZCODE") ? AiKeyResolver.CHANNEL_ZCODE : AiKeyResolver.CHANNEL_CODEX;
        } catch (RuntimeException unavailable) {
            return AiKeyResolver.CHANNEL_API;
        }
    }

    private static String messageOf(AiKeyVerifier.Verification result) {
        if (result.statusCode() == null) return "无法连接 AIServer，请稍后重试，或联系管理员检查接入配置";
        int status = result.statusCode();
        // AIServer 可能用 2xx 状态包着错误：这时只有返回内容里的错误码与说明能说明原因
        String upstream = result.upstreamError() == null ? "" : "（AIServer：" + result.upstreamError() + "）";
        if (result.ok()) return "密钥可用";
        if (status >= 200 && status < 300) return "AIServer 拒绝了这条最小请求（HTTP " + status + "，" + result.upstreamError() + "）";
        return switch (status) {
            case 401, 403 -> "密钥无效或无权使用模型 " + result.model() + upstream;
            case 404 -> "接入的地址或模型不存在，请联系管理员检查接入配置" + upstream;
            case 429 -> "请求过于频繁或额度不足" + upstream;
            default -> status >= 500 ? "AIServer 暂时不可用（HTTP " + status + "）" + upstream : "AIServer 返回 HTTP " + status + upstream;
        };
    }

    private void audit(String operator, String action, String targetId, String before, String after,
                       String result, String error, String ip) {
        audit(operator, action, AUDIT_TARGET, targetId, before, after, result, error, ip);
    }

    private void audit(String operator, String action, String target, String targetId, String before, String after,
                       String result, String error, String ip) {
        audit.operation(operator, AUDIT_PERMISSION, action, target, targetId, before, after, result, error, ip);
    }
}
