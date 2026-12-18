package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.service.system.SysConfigService;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** 每次调用均重新验证开关、录入人及可读取的模板，不依赖客户端过滤。 */
@Component
class WecomApprovalAccess {
    private static final String GROUP = "wecom.approval";
    private final SysConfigService settings;

    WecomApprovalAccess(SysConfigService settings) {
        this.settings = settings;
    }

    Scope require(String operator) {
        requireEnabledFlag();
        String allowed = settings.findPlainValue(GROUP, "allowedUsers");
        if (allowed == null || operator == null || operator.isBlank()
                || Arrays.stream(allowed.split("[,，\\s]+")).noneMatch(operator::equals)) {
            throw new AccessDeniedException("当前账号没有企微审批导入权限");
        }
        return scope();
    }

    /** 后台同步没有操作人：只校验开关、模板和凭据。 */
    Scope requireEnabled() {
        requireEnabledFlag();
        return scope();
    }

    private void requireEnabledFlag() {
        if (!"true".equalsIgnoreCase(settings.findPlainValue(GROUP, "enabled"))) {
            throw new IllegalArgumentException("企微审批导入尚未启用，请联系管理员或切换到手工录入");
        }
    }

    private Scope scope() {
        Map<String, String> templates = new LinkedHashMap<>();
        add(templates, "DEVELOPMENT", "developmentTemplateId");
        add(templates, "OPERATIONS", "operationsTemplateId");
        if (templates.isEmpty() || templates.values().stream().distinct().count() != templates.size()) {
            throw new IllegalArgumentException("请管理员检查企微审批模板配置，至少启用一个模板且模板不能重复");
        }
        String corpId = settings.requirePlainValue(GROUP, "corpId");
        if (corpId.length() > 55) {
            throw new IllegalArgumentException("请管理员检查企微企业标识");
        }
        return new Scope(corpId, settings.requireSecretValue(GROUP, "secret"), Map.copyOf(templates));
    }

    private void add(Map<String, String> templates, String type, String key) {
        String id = settings.findPlainValue(GROUP, key);
        if (id != null && !id.isBlank()) {
            templates.put(type, id.trim());
        }
    }

    /** 仅使用管理员明确维护的映射，未匹配时保留解析器的待核实提示。 */
    String displayName(String prefix, String id, String fallback) {
        if (id.matches("[a-zA-Z0-9_.@-]{1,64}")) {
            String name = settings.findPlainValue(GROUP, prefix + "." + id);
            if (name != null && !name.isBlank()) {
                return name.trim();
            }
        }
        return fallback;
    }

    record Scope(String corpId, String secret, Map<String, String> templates) {
        @Override
        public String toString() {
            return "WecomApprovalScope[redacted]";
        }
    }
}
