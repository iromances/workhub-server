package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.service.system.SysConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 按员工类型、归属人、公共密钥与通道解析一轮对话用哪把密钥（REQ-d3447596）。只负责判断来源，不持有密钥的转发。
 * <pre>
 * 员工类型       归属人状态                              ZCode 通道                  Codex 通道   API 通道
 * 平台数字员工   不看                                    公共密钥，未填写则不可执行   接入配置     接入配置
 * 私有员工       归属人已登记可用的个人密钥              归属人的个人密钥             归属人的个人密钥  归属人的个人密钥
 * 私有员工       未登记、已删除，或归属人账号已停用        不可执行（NONE）            接入配置     接入配置
 * </pre>
 * 公共 AI 密钥只作用于 ZCode 通道（Q-5）：Codex 与 API 通道的默认密钥已经是接入配置里的，由 AI 配置页管理。
 * ZCode 通道必须有对应的密钥才执行（2026-12-26 用户结论）：私有员工用归属人的个人密钥，平台数字员工用公共密钥，
 * 没有就返回 NONE，由执行开始处把轮次置为失败并说明原因；服务器 ZCode 配置里的密钥不再兜底
 * （HOST 仅为兼容历史轮次记录保留）。
 */
@Service
public class AiKeyResolver {
    public static final String CHANNEL_ZCODE = "ZCODE";
    public static final String CHANNEL_CODEX = "CODEX";
    public static final String CHANNEL_API = "API";
    /** 系统配置里的公共 AI 密钥条目，由迁移预置的密文条目。 */
    public static final String PUBLIC_KEY_GROUP = "ai";
    public static final String PUBLIC_KEY_KEY = "publicApiKey";

    private static final Logger log = LoggerFactory.getLogger(AiKeyResolver.class);

    private final AiPersonalKeyStore personalKeys;
    private final SysConfigService sysConfigs;
    private final AiCredentialCryptoService crypto;

    public AiKeyResolver(AiPersonalKeyStore personalKeys, SysConfigService sysConfigs, AiCredentialCryptoService crypto) {
        this.personalKeys = personalKeys;
        this.sysConfigs = sysConfigs;
        this.crypto = crypto;
    }

    public ResolvedAiKey resolve(AgentDefinitionEntity agent, String channel) {
        return resolve(agent == null ? null : agent.agentType(), agent == null ? null : agent.ownerName(), channel);
    }

    /** 执行开始时调用一次。私有员工取到归属人可用的个人密钥时顺带记最近使用时间；ZCode 通道没有对应密钥时返回 NONE。 */
    public ResolvedAiKey resolve(String agentType, String ownerName, String channel) {
        boolean platform = AgentDefinitionEntity.PLATFORM.equals(agentType);
        if (!platform) {
            var owner = personalKeys.usableKeyOf(ownerName);
            if (owner != null) {
                personalKeys.markUsed(owner);
                return new ResolvedAiKey(ResolvedAiKey.OWNER, owner.plain(), owner.mask(), owner.version());
            }
            // 私有员工只用归属人的个人密钥：没有就不可执行，公共密钥也不给
            if (CHANNEL_ZCODE.equals(channel)) return new ResolvedAiKey(ResolvedAiKey.NONE, null, null, 0);
        }
        if (CHANNEL_ZCODE.equals(channel)) {
            // 平台数字员工用公共 AI 密钥；未填写时不可执行，服务器 ZCode 配置里的密钥不兜底
            String publicKey = publicKey();
            return publicKey == null ? new ResolvedAiKey(ResolvedAiKey.NONE, null, null, 0)
                    : new ResolvedAiKey(ResolvedAiKey.PUBLIC, publicKey, crypto.mask(publicKey), 0);
        }
        return new ResolvedAiKey(ResolvedAiKey.PROVIDER, null, null, 0);
    }

    /** 系统配置里已填写的公共 AI 密钥明文；未填写、被停用、已删除或无法解密时为空。只在服务端内存里使用。 */
    public String publicKey() {
        String value;
        try {
            value = sysConfigs.findPlainValue(PUBLIC_KEY_GROUP, PUBLIC_KEY_KEY);
        } catch (RuntimeException broken) {
            log.warn("公共 AI 密钥无法读取，按未填写处理. reasonType={}", broken.getClass().getSimpleName());
            return null;
        }
        return value == null || value.isBlank() ? null : value.trim();
    }

    public boolean publicKeyConfigured() { return publicKey() != null; }
}
