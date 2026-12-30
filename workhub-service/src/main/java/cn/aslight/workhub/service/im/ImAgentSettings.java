package cn.aslight.workhub.service.im;

import cn.aslight.workhub.service.system.SysConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Map;

/**
 * Agent 接入的系统配置（REQ-f28567e3，Design 3.5 的配置项表，组 agent.integration）。每次都现读，管理员在系统配置页改了立即生效：
 * 关掉 enabled，连接器下一轮就停。
 *
 * <p>值在库里都是 TEXT，由这里转成数字。缺的键取默认值；enabled 缺省是关。数字填得不合法时取默认值并记一条告警
 * （同一条告警只记一次，不会每一轮都刷），不让连接器因为一个配置项停摆。
 */
@Service
public class ImAgentSettings {

    public static final String CONFIG_GROUP = "agent.integration";
    public static final String DEFAULT_RUN_MODE = "SERVER";
    public static final int DEFAULT_POLL_INTERVAL_MS = 2_000;
    public static final int DEFAULT_MAX_CONCURRENT_TASKS = 4;
    public static final int DEFAULT_RESULT_MAX_LENGTH = 9_000;
    /** 连接器每秒跑一轮，拉任务间隔比它还小没有意义。 */
    static final int MIN_POLL_INTERVAL_MS = 1_000;
    static final int MAX_POLL_INTERVAL_MS = 300_000;
    static final int MAX_CONCURRENT_TASKS_LIMIT = 1_000;

    private static final Logger log = LoggerFactory.getLogger(ImAgentSettings.class);

    /**
     * agent.integration 这组配置的当前值。defaultModel、defaultReasoningLevel 没有配置时为 null，
     * 新建数字员工时由绑定服务给出明确的错误。
     */
    public record Settings(boolean enabled, String defaultRunMode, String defaultModel, String defaultReasoningLevel,
                           int pollIntervalMs, int maxConcurrentTasks, int resultMaxLength, boolean writeEnabled) {
    }

    private final SysConfigService configs;
    private volatile String lastWarning;

    @Autowired
    public ImAgentSettings(SysConfigService configs) {
        this.configs = configs;
    }

    /** 现读一遍 agent.integration 这组配置。 */
    public Settings current() {
        Map<String, String> values = configs == null ? Map.of() : configs.findPlainValues(CONFIG_GROUP);
        return new Settings(
                Boolean.parseBoolean(nullToEmpty(values.get("enabled")).trim()),
                defaultOf(trim(values.get("defaultRunMode")), DEFAULT_RUN_MODE),
                trim(values.get("defaultModel")),
                trim(values.get("defaultReasoningLevel")),
                number(values, "pollIntervalMs", DEFAULT_POLL_INTERVAL_MS, MIN_POLL_INTERVAL_MS, MAX_POLL_INTERVAL_MS),
                number(values, "maxConcurrentTasks", DEFAULT_MAX_CONCURRENT_TASKS, 1, MAX_CONCURRENT_TASKS_LIMIT),
                number(values, "resultMaxLength", DEFAULT_RESULT_MAX_LENGTH, 1, 1_000_000),
                Boolean.parseBoolean(nullToEmpty(values.get("writeEnabled")).trim()));
    }

    private int number(Map<String, String> values, String key, int defaultValue, int min, int max) {
        String raw = trim(values.get(key));
        if (raw == null) {
            return defaultValue;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(raw);
        } catch (NumberFormatException notANumber) {
            parsed = Integer.MIN_VALUE;
        }
        if (parsed < min || parsed > max) {
            warn("系统配置 agent.integration." + key + " 的值「" + raw + "」不是 " + min + " 到 " + max + " 之间的整数，暂按默认值 " + defaultValue + " 处理");
            return defaultValue;
        }
        return parsed;
    }

    private void warn(String message) {
        if (!message.equals(lastWarning)) {
            lastWarning = message;
            log.warn(message);
        }
    }

    /** 默认运行方式只认 SERVER（不分大小写）：本地运行已不再提供，配置里还留着 LOCAL 或别的值时回落到 SERVER。 */
    private static String defaultOf(String value, String fallback) {
        return "SERVER".equalsIgnoreCase(value) ? value.toUpperCase(Locale.ROOT) : fallback;
    }

    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
