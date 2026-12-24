package cn.aslight.workhub.service.ops.lts;

import cn.aslight.workhub.service.system.SysConfigService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 从系统配置生成华为云 LTS 的读取配置（REQ-ac608c0d，配置组 {@code lts.alert}）。
 * 没有环境变量形式的旧配置：配置组里没有 {@code enabled} 就按未启用处理。
 * AK、SK 只接受加密类型的配置项，明文类型一律拒绝。
 */
@Service
public class LtsAlertRuntimeConfigService {

    static final String CONFIG_GROUP = "lts.alert";
    private static final Pattern REGION_PATTERN = Pattern.compile("[a-z0-9-]{2,64}");
    private static final Pattern FIELD_PATTERN = Pattern.compile("[A-Za-z0-9_@.-]+");
    static final String FORMAT_JSON = "JSON";
    static final String FORMAT_TEXT = "TEXT";

    private final SysConfigService sysConfigService;

    @Autowired
    public LtsAlertRuntimeConfigService(SysConfigService sysConfigService) {
        this.sysConfigService = sysConfigService;
    }

    /** 当前配置。未启用时其余项可以为空；启用时校验必填项、取值范围和密钥类型。 */
    public LtsAlertRuntimeConfig current() {
        Map<String, String> values = sysConfigService.findPlainValues(CONFIG_GROUP);
        String configuredEnabled = trim(values.get("enabled"));
        if (configuredEnabled == null || !booleanValue(values, "enabled", configuredEnabled)) {
            return disabledConfig();
        }
        String region = required(values, "region");
        if (!REGION_PATTERN.matcher(region).matches()) {
            throw new IllegalStateException("LTS系统配置非法：" + CONFIG_GROUP + ".region");
        }
        String endpoint = trim(values.get("endpoint"));
        endpoint = endpoint == null ? "https://lts." + region + ".myhuaweicloud.com" : validateEndpoint(endpoint);
        String format = trim(values.get("contentFormat"));
        format = (format == null ? FORMAT_JSON : format).toUpperCase(Locale.ROOT);
        if (!FORMAT_JSON.equals(format) && !FORMAT_TEXT.equals(format)) {
            throw new IllegalStateException("LTS系统配置非法：" + CONFIG_GROUP + ".contentFormat");
        }
        return new LtsAlertRuntimeConfig(
                true,
                region,
                endpoint,
                required(values, "projectId"),
                secret("ak"),
                secret("sk"),
                positiveInt(values, "connectTimeoutSeconds", 5, 1, 120),
                positiveInt(values, "requestTimeoutSeconds", 30, 1, 120),
                positiveInt(values, "pageSize", 500, 1, 2000),
                positiveInt(values, "maxEventsPerRun", 2000, 1, 10_000),
                positiveInt(values, "lookbackMinutes", 10, 1, 1440),
                booleanValue(values, "reconcileCount", defaultValue(trim(values.get("reconcileCount")), "true")),
                positiveInt(values, "maxConcurrency", 4, 1, 16),
                format,
                field(values, "serviceField", "appName"),
                field(values, "levelField", "level"),
                field(values, "errorLevel", "ERROR").toUpperCase(Locale.ROOT),
                field(values, "loggerField", "logger_name"),
                field(values, "messageField", "message"),
                field(values, "errorTypeField", null),
                field(values, "stackTraceField", "stack_trace"),
                field(values, "traceIdField", "TID"),
                field(values, "requestIdField", null)
        );
    }

    private LtsAlertRuntimeConfig disabledConfig() {
        return new LtsAlertRuntimeConfig(false, null, null, null, null, null, 5, 30, 500, 2000, 10, true, 4,
                FORMAT_JSON, "appName", "level", "ERROR", "logger_name", "message", null, "stack_trace", "TID", null);
    }

    /** 接口地址只能是大写或小写字母的 https，不能带用户信息、查询串和片段。 */
    static String validateEndpoint(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("LTS系统配置非法：" + CONFIG_GROUP + ".endpoint");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalStateException("LTS系统配置非法：" + CONFIG_GROUP + ".endpoint（必须是 https 地址）");
        }
        return value.replaceAll("/+$", "");
    }

    /** 密钥必须是启用的加密类型配置；缺失和类型不对分开报，报错里不带任何密钥内容。 */
    private String secret(String key) {
        if (sysConfigService.findPlainValue(CONFIG_GROUP, key) == null) {
            throw new IllegalStateException("LTS系统配置缺失：" + CONFIG_GROUP + "." + key);
        }
        try {
            return sysConfigService.requireSecretValue(CONFIG_GROUP, key);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("LTS系统配置非法：" + CONFIG_GROUP + "." + key + "（必须是加密类型）");
        }
    }

    /** 字段名既是从 content 里取值的名称，也是 labels 过滤的键；fallback 为空表示这一项可以不配。 */
    private String field(Map<String, String> values, String key, String fallback) {
        String value = defaultValue(trim(values.get(key)), fallback);
        if (value == null) {
            return null;
        }
        if (!FIELD_PATTERN.matcher(value).matches()) {
            throw new IllegalStateException("LTS系统配置非法：" + CONFIG_GROUP + "." + key);
        }
        return value;
    }

    private String required(Map<String, String> values, String key) {
        String value = trim(values.get(key));
        if (value == null) {
            throw new IllegalStateException("LTS系统配置缺失：" + CONFIG_GROUP + "." + key);
        }
        return value;
    }

    private int positiveInt(Map<String, String> values, String key, int defaultValue, int min, int max) {
        String value = trim(values.get(key));
        if (value == null) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < min || parsed > max) {
                throw new NumberFormatException();
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("LTS系统配置非法：" + CONFIG_GROUP + "." + key);
        }
    }

    private boolean booleanValue(Map<String, String> values, String key, String value) {
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalStateException("LTS系统配置非法：" + CONFIG_GROUP + "." + key);
    }

    private String defaultValue(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private String trim(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
