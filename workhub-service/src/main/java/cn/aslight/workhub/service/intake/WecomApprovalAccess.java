package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.service.system.SysConfigService;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** 每次调用均重新验证开关及可读取的模板，不依赖客户端过滤；不按账号设限（REQ-47e72fa4 v1.1 取消 allowedUsers）。 */
@Component
class WecomApprovalAccess {
    private static final String GROUP = "wecom.approval";
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_.@-]{1,64}");
    private final SysConfigService settings;
    private final WecomApprovalDirectory directory;

    WecomApprovalAccess(SysConfigService settings, WecomApprovalDirectory directory) {
        this.settings = settings;
        this.directory = directory;
    }

    /** 页面查询、预览、收录，手动与定时同步，MCP 回退共用：只校验开关、模板和凭据。 */
    Scope require() {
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

    /**
     * 显示名：管理员明确维护的映射优先，其次企微通讯录（REQ-c90e9b73：user 前缀按 userid 取成员姓名，
     * department 前缀按部门 id 取部门名称），都没有时保留调用方给的兜底（解析器的待核实提示、userid 本身）。
     * id 不合法时不去读通讯录。
     */
    String displayName(Scope scope, String prefix, String id, String fallback) {
        if (id == null || !ID.matcher(id).matches()) {
            return fallback;
        }
        String name = settings.findPlainValue(GROUP, prefix + "." + id);
        if (name != null && !name.isBlank()) {
            return name.trim();
        }
        WecomApprovalDirectory.Directory contacts = directory.load(scope);
        String fromDirectory = switch (prefix) {
            case "user" -> contacts.user(id);
            case "department" -> contacts.department(id);
            default -> null;
        };
        return fromDirectory == null ? fallback : fromDirectory;
    }

    record Scope(String corpId, String secret, Map<String, String> templates) {
        @Override
        public String toString() {
            return "WecomApprovalScope[redacted]";
        }
    }
}
