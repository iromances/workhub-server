package cn.aslight.workhub.service.ai;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * 一轮对话实际使用的密钥来源（REQ-d3447596）。密钥跟人走：私有员工用归属人的个人 AI 密钥，平台数字员工用公共 AI 密钥，
 * ZCode 通道没有对应密钥时不可执行（NONE，2026-12-26 用户结论），服务器 ZCode 配置里的密钥不再兜底。
 * <p>key 非空表示用这把密钥：PUBLIC 是系统配置里的公共 AI 密钥，OWNER 是归属人的个人 AI 密钥。
 * key 为空表示沿用该通道现有的密钥：PROVIDER 是接入配置里的密钥；HOST 是历史轮次可能记录的服务器 ZCode 配置密钥，
 * 解析器不再返回它；NONE 不沿用任何密钥，执行开始时据此把轮次置为失败。
 * 明文只在服务端内存与中继进程里使用，不进日志、事件、审计与响应，所以不参与 JSON 序列化。
 */
public record ResolvedAiKey(String source, @JsonIgnore String key, String mask, int version) {
    public static final String PUBLIC = "PUBLIC";
    public static final String HOST = "HOST";
    public static final String PROVIDER = "PROVIDER";
    public static final String OWNER = "OWNER";
    public static final String NONE = "NONE";

    public ResolvedAiKey {
        if (!PUBLIC.equals(source) && !HOST.equals(source) && !PROVIDER.equals(source) && !OWNER.equals(source)
                && !NONE.equals(source)) {
            throw new IllegalArgumentException("未知的密钥来源: " + source);
        }
    }

    /** 是否用解析出来的密钥替换通道默认密钥。 */
    public boolean overrides() { return key != null && !key.isBlank(); }

    /** 说明文字：来源与掩码，不含密钥。 */
    public String label() {
        return switch (source) {
            case PUBLIC -> "公共 AI 密钥 " + mask;
            case OWNER -> "个人 AI 密钥 " + mask;
            case HOST -> "服务器 ZCode 配置密钥";
            case NONE -> "密钥未就绪，无法执行";
            default -> "接入配置密钥";
        };
    }

    @Override
    public String toString() { return "ResolvedAiKey[source=" + source + ", version=" + version + "]"; }
}
