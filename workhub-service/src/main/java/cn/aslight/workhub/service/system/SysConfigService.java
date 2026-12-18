package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysConfigMapper;
import cn.aslight.workhub.model.system.SysConfigItemEntity;
import cn.aslight.workhub.model.system.SysConfigResponse;
import cn.aslight.workhub.model.system.SysConfigSaveRequest;
import cn.aslight.workhub.service.payment.PaymentCryptoService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统配置服务。
 */
@Service
public class SysConfigService {

    public static final String VALUE_TYPE_TEXT = "TEXT";
    public static final String VALUE_TYPE_SECRET = "SECRET";

    private final SysConfigMapper sysConfigMapper;
    private final PaymentCryptoService cryptoService;
    private final SystemAuditService auditService;

    public SysConfigService(SysConfigMapper sysConfigMapper, PaymentCryptoService cryptoService) {
        this(sysConfigMapper, cryptoService, null);
    }

    @Autowired
    public SysConfigService(SysConfigMapper sysConfigMapper,
                            PaymentCryptoService cryptoService,
                            SystemAuditService auditService) {
        this.sysConfigMapper = sysConfigMapper;
        this.cryptoService = cryptoService;
        this.auditService = auditService;
    }

    public List<SysConfigResponse> list(String configGroup, String keyword) {
        return sysConfigMapper.findAll(trimToNull(configGroup), trimToNull(keyword)).stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional
    public SysConfigResponse create(SysConfigSaveRequest request) {
        return create(request, null, null);
    }

    @Transactional
    public SysConfigResponse create(SysConfigSaveRequest request, String operator, String ip) {
        requireUnmanagedKey(request.getConfigGroup(), request.getConfigKey());
        SysConfigItemEntity entity = toEntity(new SysConfigItemEntity(), request);
        sysConfigMapper.insert(entity);
        SysConfigItemEntity created = requireExisting(entity.getId());
        audit("CREATE", null, created, operator, ip);
        return toResponse(created);
    }

    @Transactional
    public SysConfigResponse update(Long id, SysConfigSaveRequest request) {
        return update(id, request, null, null);
    }

    @Transactional
    public SysConfigResponse update(Long id, SysConfigSaveRequest request, String operator, String ip) {
        SysConfigItemEntity existing = requireExisting(id);
        requireUnmanagedKey(existing.getConfigGroup(), existing.getConfigKey());
        requireUnmanagedKey(request.getConfigGroup(), request.getConfigKey());
        String beforeSnapshot = auditSnapshot(existing);
        SysConfigItemEntity entity = toEntity(existing, request);
        entity.setId(id);
        sysConfigMapper.update(entity);
        SysConfigItemEntity updated = requireExisting(id);
        audit("UPDATE", beforeSnapshot, updated, operator, ip);
        return toResponse(updated);
    }

    private void requireUnmanagedKey(String group, String key) {
        if (GitlabSettingsService.managed(group, key)) {
            throw new IllegalArgumentException("请到“系统集成 → GitLab”维护该配置");
        }
    }

    List<SysConfigItemEntity> gitlabSettings(boolean lock) {
        return lock ? sysConfigMapper.lockGitlabSettings() : sysConfigMapper.findAll(GitlabSettingsService.GROUP, null);
    }

    List<String> gitlabOverrideGroups() {
        return sysConfigMapper.gitlabOverrideGroups();
    }

    /** 仅供 GitLab 专用表单在持有配置行锁的事务内调用，审计由系统集成统一记录。 */
    void saveGitlabSetting(SysConfigItemEntity current, String key, String name, String value) {
        if (!GitlabSettingsService.managed(GitlabSettingsService.GROUP, key)) {
            throw new IllegalArgumentException("不支持的 GitLab 配置项");
        }
        var request = new SysConfigSaveRequest();
        request.setConfigGroup(GitlabSettingsService.GROUP);
        request.setConfigKey(key);
        request.setConfigName(name);
        request.setValueType("accessToken".equals(key) ? VALUE_TYPE_SECRET : VALUE_TYPE_TEXT);
        request.setValue(value);
        request.setRemark(current == null ? null : current.getRemark());
        var entity = toEntity(current == null ? new SysConfigItemEntity() : current, request);
        if (current == null) {
            sysConfigMapper.insert(entity);
        } else {
            sysConfigMapper.update(entity);
        }
    }

    public String requirePlainValue(String configGroup, String configKey) {
        SysConfigItemEntity entity = sysConfigMapper.findEnabledByKey(configGroup, configKey);
        if (entity == null) {
            throw new IllegalArgumentException("系统配置不存在或未启用：" + configGroup + "." + configKey);
        }
        String value = resolvePlainValue(entity);
        if (value == null) {
            throw new IllegalArgumentException("系统配置值为空：" + configGroup + "." + configKey);
        }
        return value;
    }

    public String findPlainValue(String configGroup, String configKey) {
        SysConfigItemEntity entity = sysConfigMapper.findEnabledByKey(configGroup, configKey);
        return entity == null ? null : resolvePlainValue(entity);
    }

    /** 集成凭据只从已启用的加密配置取值，避免把普通文本配置当作密钥引用。 */
    public String requireSecretValue(String configGroup, String configKey) {
        var entity = sysConfigMapper.findEnabledByKey(configGroup, configKey);
        if (entity == null || !VALUE_TYPE_SECRET.equals(entity.getValueType())) throw new IllegalArgumentException("密钥配置不存在、未启用或不是加密类型：" + configGroup + "." + configKey);
        String value = resolvePlainValue(entity);
        if (value == null) throw new IllegalArgumentException("密钥配置值为空：" + configGroup + "." + configKey);
        return value;
    }

    /**
     * 供服务端运行时一次性读取同组已启用配置，敏感值只在当前进程内解密，不得用于接口响应。
     */
    public Map<String, String> findPlainValues(String configGroup) {
        Map<String, String> values = new LinkedHashMap<>();
        for (SysConfigItemEntity entity : sysConfigMapper.findAll(requireValue(configGroup, "配置分组不能为空"), null)) {
            if (!Boolean.TRUE.equals(entity.getEnabled())) {
                continue;
            }
            String value = resolvePlainValue(entity);
            if (value != null) {
                values.put(entity.getConfigKey(), value);
            }
        }
        return Map.copyOf(values);
    }

    private SysConfigItemEntity requireExisting(Long id) {
        SysConfigItemEntity entity = sysConfigMapper.findById(id);
        if (entity == null) {
            throw new IllegalArgumentException("系统配置不存在");
        }
        return entity;
    }

    private SysConfigItemEntity toEntity(SysConfigItemEntity entity, SysConfigSaveRequest request) {
        String valueType = normalizeValueType(request.getValueType());
        String value = trimToNull(request.getValue());
        entity.setConfigGroup(requireValue(request.getConfigGroup(), "配置分组不能为空"));
        entity.setConfigKey(requireValue(request.getConfigKey(), "配置键不能为空"));
        entity.setConfigName(requireValue(request.getConfigName(), "配置名称不能为空"));
        entity.setValueType(valueType);
        entity.setEnabled(request.getEnabled() == null || request.getEnabled());
        entity.setRemark(trimToNull(request.getRemark()));
        if (VALUE_TYPE_SECRET.equals(valueType)) {
            if (value != null) {
                entity.setEncryptedValue(cryptoService.encrypt(value));
                entity.setMaskedValue(cryptoService.mask(value));
            }
            entity.setPlainValue(null);
        } else {
            entity.setPlainValue(value);
            entity.setEncryptedValue(null);
            entity.setMaskedValue(null);
        }
        return entity;
    }

    private SysConfigResponse toResponse(SysConfigItemEntity entity) {
        return new SysConfigResponse(
                entity.getId(),
                entity.getConfigGroup(),
                entity.getConfigKey(),
                entity.getConfigName(),
                entity.getValueType(),
                GitlabSettingsService.managed(entity.getConfigGroup(), entity.getConfigKey())
                        ? GitlabSettingsService.displayValue(entity)
                        : VALUE_TYPE_SECRET.equals(entity.getValueType()) ? entity.getMaskedValue() : entity.getPlainValue(),
                entity.getEnabled(),
                entity.getRemark(),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }

    private String resolvePlainValue(SysConfigItemEntity entity) {
        if (VALUE_TYPE_SECRET.equals(entity.getValueType())) {
            if (entity.getEncryptedValue() == null || entity.getEncryptedValue().isBlank()) {
                return null;
            }
            return cryptoService.decrypt(entity.getEncryptedValue());
        }
        return trimToNull(entity.getPlainValue());
    }

    private void audit(String actionType,
                       String beforeSnapshot,
                       SysConfigItemEntity after,
                       String operator,
                       String ip) {
        if (auditService == null) {
            return;
        }
        auditService.operation(
                operator,
                "system:config:manage",
                actionType,
                "SYS_CONFIG_ITEM",
                String.valueOf(after.getId()),
                beforeSnapshot,
                auditSnapshot(after),
                "SUCCESS",
                null,
                ip
        );
    }

    private String auditSnapshot(SysConfigItemEntity entity) {
        if (entity == null) {
            return null;
        }
        return "{configGroup=%s, configKey=%s, valueType=%s, enabled=%s, value=***}"
                .formatted(entity.getConfigGroup(), entity.getConfigKey(),
                        entity.getValueType(), entity.getEnabled());
    }

    private String normalizeValueType(String valueType) {
        String normalized = requireValue(valueType, "配置值类型不能为空").toUpperCase();
        if (!VALUE_TYPE_TEXT.equals(normalized) && !VALUE_TYPE_SECRET.equals(normalized)) {
            throw new IllegalArgumentException("配置值类型只支持 TEXT 或 SECRET");
        }
        return normalized;
    }

    private String requireValue(String value, String message) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            throw new IllegalArgumentException(message);
        }
        return normalized;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
