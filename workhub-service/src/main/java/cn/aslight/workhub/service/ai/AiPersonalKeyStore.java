package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.config.AiProperties;
import cn.aslight.workhub.dao.ai.AiPersonalKeyMapper;
import cn.aslight.workhub.model.ai.AiPersonalKeyEntity;
import cn.aslight.workhub.service.auth.PermissionContextService;
import com.fasterxml.jackson.annotation.JsonIgnore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 个人 AI 密钥的存取（REQ-d3447596）：读行、登记、替换、删除、判断归属人的密钥当前是否可用、记最近使用时间、
 * 取归属人名下的私有员工。
 * 不含审计与接口语义，供 {@link AiKeyResolver} 与 {@link AiPersonalKeyService} 共用，两者之间不互相依赖。
 */
@Component
public class AiPersonalKeyStore {
    private static final Logger log = LoggerFactory.getLogger(AiPersonalKeyStore.class);

    private final AiPersonalKeyMapper keys;
    private final AiCredentialCryptoService crypto;
    private final AiProperties properties;
    private final PermissionContextService permissions;

    public AiPersonalKeyStore(AiPersonalKeyMapper keys, AiCredentialCryptoService crypto, AiProperties properties,
                              PermissionContextService permissions) {
        this.keys = keys;
        this.crypto = crypto;
        this.properties = properties;
        this.permissions = permissions;
    }

    /** 开关 workhub.ai.personal-key.enabled。 */
    public boolean enabled() { return properties.getPersonalKey().isEnabled(); }

    public AiPersonalKeyEntity rowOf(Long userId) { return keys.findByUserId(userId); }

    public List<AiPersonalKeyMapper.OwnedAgent> privateAgentsOf(String ownerName) { return keys.listPrivateAgents(ownerName); }

    /** 首次登记：新建本人的一行，版本为 1。 */
    public AiPersonalKeyEntity insert(Long userId, String encrypted, String mask, String operator) {
        var entity = new AiPersonalKeyEntity();
        entity.setUserId(userId);
        entity.setSecretEncrypted(encrypted);
        entity.setSecretMask(mask);
        entity.setVersion(1);
        entity.setCreateBy(operator);
        keys.insert(entity);
        return entity;
    }

    /** 替换：密文与掩码换成新值，版本加一。 */
    public int replaceSecret(Long rowId, String encrypted, String mask, String operator) {
        return keys.replaceSecret(rowId, encrypted, mask, operator);
    }

    /** 删除：只清空密文与掩码，行保留；返回 0 表示本来就没有密钥。 */
    public int clearSecret(Long rowId, String operator) { return keys.clearSecret(rowId, operator); }

    /**
     * 归属人当前可用的个人密钥：已登记、功能开启、归属人账号启用中、密文可解密，缺一为空，由调用方回落到别的来源。
     * 主密钥缺失或密文损坏时按未登记处理并记一条告警日志，不抛出。
     */
    public PersonalKey usableKeyOf(String ownerName) {
        if (!enabled() || ownerName == null || ownerName.isBlank()) return null;
        Long userId;
        try {
            userId = permissions.requireActiveUser(ownerName).getId();
        } catch (RuntimeException inactive) {
            // 归属人账号已停用、已锁定或不存在
            return null;
        }
        var row = keys.findByUserId(userId);
        if (row == null || row.getSecretEncrypted() == null || row.getSecretEncrypted().isBlank()) return null;
        try {
            String plain = crypto.decrypt(row.getSecretEncrypted());
            if (plain == null || plain.isBlank()) return null;
            return new PersonalKey(row.getId(), plain, row.getSecretMask(), row.getVersion() == null ? 0 : row.getVersion());
        } catch (RuntimeException broken) {
            log.warn("个人 AI 密钥无法解密，按未登记处理. userId={}, reasonType={}", userId, broken.getClass().getSimpleName());
            return null;
        }
    }

    /** 记最近一次被轮次使用的时间。只是统计，写失败不影响轮次。 */
    public void markUsed(PersonalKey key) {
        try {
            keys.touchLastUsed(key.rowId());
        } catch (RuntimeException ex) {
            log.warn("个人 AI 密钥的最近使用时间未更新. rowId={}, reasonType={}", key.rowId(), ex.getClass().getSimpleName());
        }
    }

    /** 可用的个人密钥：明文只在服务端内存里使用。 */
    public record PersonalKey(Long rowId, @JsonIgnore String plain, String mask, int version) {
        @Override
        public String toString() { return "PersonalKey[rowId=" + rowId + ", mask=" + mask + ", version=" + version + "]"; }
    }
}
