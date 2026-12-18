package cn.aslight.workhub.service.system;

import cn.aslight.workhub.model.system.IntegrationConfigResponse.GitlabConfig;
import cn.aslight.workhub.model.system.IntegrationConfigSaveRequest.GitlabSave;
import cn.aslight.workhub.model.system.SysConfigItemEntity;
import cn.aslight.workhub.service.agent.AgentCodePolicy;
import cn.aslight.workhub.service.runtime.InstanceDirectories;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** GitLab 全局配置和仓库访问策略。业务线覆盖和数字员工交付授权沿用原数据源。 */
@Service
public class GitlabSettingsService {
    static final String GROUP = "gitlab.global";
    private static final Set<String> KEYS = Set.of("webapiurl", "sshhost", "accesstoken", "productionbranch");
    private final SysConfigService configs;
    private final InstanceDirectories directories;

    public GitlabSettingsService(SysConfigService configs) {
        this(configs, InstanceDirectories.defaults());
    }

    @Autowired
    public GitlabSettingsService(SysConfigService configs, InstanceDirectories directories) {
        this.configs = configs;
        this.directories = directories;
    }

    public String productionBranch() {
        return branch(configs.findPlainValue(GROUP, "productionBranch"));
    }

    public String webApiUrl() {
        return address(configs.requirePlainValue(GROUP, "webApiUrl"));
    }

    public String accessToken() {
        return token(configs.requirePlainValue(GROUP, "accessToken"));
    }

    public String sshHost() {
        return host(configs.findPlainValue(GROUP, "sshHost"));
    }

    /** 地址与令牌由一条查询取得。并发切换实例时不会把旧令牌带到新地址。 */
    public Connection connection() {
        // 老配置可能按 WebApiUrl、ACCESSTOKEN 等拼写入库，和配置表的大小写不敏感查找保持一致。
        var values = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        values.putAll(configs.findPlainValues(GROUP));
        return new Connection(address(values.get("webApiUrl")), token(values.get("accessToken")),
                values.get("productionBranch"));
    }

    public record Connection(String webApiUrl, @com.fasterxml.jackson.annotation.JsonIgnore String accessToken,
                             String productionBranch) {
        public String productionBranch() {
            return branch(productionBranch);
        }

        @Override
        public String toString() {
            return "GitLab connection [redacted]";
        }
    }

    /** 提供 MCP 资源摘要时无需解密令牌，旧地址含账号密码时也不能直接回显。 */
    public Map<String, Object> catalogSummary() {
        var rows = settings(false);
        var summary = new java.util.LinkedHashMap<String, Object>();
        summary.put("webApiUrl", activeValue(rows.get("webApiUrl")));
        summary.put("sshHost", activeValue(rows.get("sshHost")));
        summary.put("accessTokenConfigured", configured(rows.get("accessToken")));
        return summary;
    }

    GitlabConfig view() {
        var rows = settings(false);
        return new GitlabConfig(activeValue(rows.get("webApiUrl")), activeValue(rows.get("sshHost")),
                configured(rows.get("accessToken")), branch(activeValue(rows.get("productionBranch"))),
                directories.repositories.toString(), "项目管理中的业务线 GitLab 组（gitlabGroupName）",
                configs.gitlabOverrideGroups(), "数字员工沿用 agent.gitlab 的交付绑定和授权。",
                "指定需求时读取研发分支。未指定时，按业务线、环境、仓库和部署目标核实发版分支，合测读取合测分支。",
                "每次列目录、搜索和读取文件前核对远端完整提交 SHA。提交变化时准备新版本。",
                "同一实例、项目和提交共享只读快照。已开始的读取继续使用原版本。",
                "按仓库协调同步。各写入任务使用独立工作区。",
                "分支不明、无法核验或同步失败时停止读取，不返回旧代码。");
    }

    /** 在系统集成的保存事务内执行。先完整校验，再写入变更字段。 */
    List<String> save(GitlabSave input) {
        String url = address(input.getWebApiUrl());
        String ssh = host(input.getSshHost());
        String production = branch(input.getProductionBranch());
        String supplied = trim(input.accessToken());
        var rows = settings(true);
        if (supplied == null) {
            if (!configured(rows.get("accessToken"))) {
                throw new IllegalArgumentException("首次配置 GitLab 必须填写访问令牌");
            }
            if (!url.equals(activeValue(rows.get("webApiUrl")))) {
                throw new IllegalArgumentException("更换 GitLab 服务地址时必须重新填写访问令牌");
            }
        } else {
            token(supplied);
        }
        var changed = new ArrayList<String>();
        saveText(rows, changed, "webApiUrl", "GitLab 服务地址", url);
        saveText(rows, changed, "sshHost", "GitLab SSH 主机", ssh);
        saveText(rows, changed, "productionBranch", "GitLab 生产默认分支", production);
        if (supplied != null) {
            configs.saveGitlabSetting(rows.get("accessToken"), "accessToken", "GitLab 访问令牌", supplied);
            changed.add("accessToken");
        }
        return changed;
    }

    private void saveText(Map<String, SysConfigItemEntity> rows, List<String> changed,
                          String key, String name, String value) {
        var row = rows.get(key);
        if (value == null && row == null) return;
        if (row != null && Boolean.TRUE.equals(row.getEnabled()) && SysConfigService.VALUE_TYPE_TEXT.equals(row.getValueType())
                && java.util.Objects.equals(value, row.getPlainValue())) return;
        configs.saveGitlabSetting(row, key, name, value);
        changed.add(key);
    }

    private Map<String, SysConfigItemEntity> settings(boolean lock) {
        var rows = new TreeMap<String, SysConfigItemEntity>(String.CASE_INSENSITIVE_ORDER);
        for (var row : configs.gitlabSettings(lock)) rows.put(row.getConfigKey(), row);
        return rows;
    }

    static boolean managed(String group, String key) {
        return GROUP.equals(normalize(group)) && KEYS.contains(normalize(key));
    }

    // 与不区分大小写及重音的配置唯一键匹配，通用入口同时检查改名前后的键。
    private static String normalize(String value) {
        if (value == null) return "";
        return Normalizer.normalize(value, Normalizer.Form.NFKD).replaceAll("[\\p{M}\\p{Cf}]", "")
                .trim().toLowerCase(Locale.ROOT);
    }

    private static boolean configured(SysConfigItemEntity row) {
        return row != null && Boolean.TRUE.equals(row.getEnabled())
                && SysConfigService.VALUE_TYPE_SECRET.equals(row.getValueType()) && trim(row.getEncryptedValue()) != null;
    }

    private static String activeValue(SysConfigItemEntity row) {
        return row != null && Boolean.TRUE.equals(row.getEnabled()) ? displayValue(row) : null;
    }

    /** 存量明文令牌或带凭据的地址也不回显。保留专用表单纠正无效旧值的能力。 */
    static String displayValue(SysConfigItemEntity row) {
        String value = trim(row.getPlainValue());
        if ("accesstoken".equals(normalize(row.getConfigKey()))) return configured(row) ? "已配置" : "未配置";
        if (value == null || !SysConfigService.VALUE_TYPE_TEXT.equals(row.getValueType())) return null;
        try {
            return switch (normalize(row.getConfigKey())) {
                case "webapiurl" -> address(value);
                case "sshhost" -> host(value);
                case "productionbranch" -> branch(value);
                default -> null;
            };
        } catch (IllegalArgumentException invalidLegacyValue) {
            return null;
        }
    }

    private static String branch(String value) {
        String branch = trim(value);
        if (branch == null) return "master";
        AgentCodePolicy.branch(branch);
        if (branch.equals("HEAD") || branch.startsWith("refs/") || branch.contains(".lock/")) {
            throw new IllegalArgumentException("请输入有效的 GitLab 生产分支名");
        }
        return branch;
    }

    private static String address(String raw) {
        String value = trim(raw);
        if (value == null) throw new IllegalArgumentException("GitLab 地址未配置（gitlab.global.webApiUrl）");
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("GitLab 服务地址格式有误");
        }
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || !uri.getRawPath().matches("(/[A-Za-z0-9_-]+)*/?")) {
            throw new IllegalArgumentException("请填写有效的 HTTP 或 HTTPS 服务地址，不含账号、密码、查询参数或片段");
        }
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static String host(String raw) {
        String value = trim(raw);
        if (value == null) return null;
        if (!value.matches("(ssh://)?(git@)?([A-Za-z0-9_.-]+|\\[[a-fA-F0-9:]+])(:[0-9]{1,5})?")) {
            throw new IllegalArgumentException("请输入有效的 SSH 主机名和可选端口");
        }
        return value;
    }

    private static String token(String value) {
        if (trim(value) == null) throw new IllegalArgumentException("未配置 GitLab 访问令牌（gitlab.global.accessToken）");
        if (value.chars().anyMatch(c -> c <= 32 || c >= 127)) {
            throw new IllegalArgumentException("GitLab 访问令牌格式有误");
        }
        return value;
    }

    private static String trim(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
