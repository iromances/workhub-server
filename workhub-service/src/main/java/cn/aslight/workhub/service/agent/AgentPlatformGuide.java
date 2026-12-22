package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.project.BusinessLineLabels;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.AccountingMonitorConfigEntity;
import cn.aslight.workhub.service.ops.AccountingMonitorService;
import cn.aslight.workhub.service.ops.AccountingRuleInitializer;
import cn.aslight.workhub.service.system.SysConfigService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 平台数据指南：库表坐标等数据路由信息由平台统一维护并注入每轮运行，职责与任务描述只写业务语义。 */
@Service
public class AgentPlatformGuide {
    enum Channel { API, CLI, CLI_WITH_MCP }
    public static final String CONFIG_GROUP = "agent.runtime";
    public static final String CONFIG_KEY = "dataGuide";
    private static final String FALLBACK = "（未配置平台数据指南：可用 list_mcp_targets 与 get_business_line_context 发现数据库目标与上下文；"
            + "排查某条业务线先用 get_troubleshooting_context 一次取得仓库、目标与日志范围，查库前用 describe_business_schema 取表结构；"
            + "结论必须说明数据来源受限，不得虚构查询。）";

    private final SysConfigService configs;
    private AccountingMonitorService monitors;
    @Autowired
    public void setMonitors(AccountingMonitorService service) { monitors = service; }
    private AccountingRuleInitializer ruleInitializer;
    @Autowired(required = false)
    public void setRuleInitializer(AccountingRuleInitializer service) { ruleInitializer = service; }
    private static final String MONITOR_LIMITS = """
            一致性场景仅手动或明确任务执行，不按 check_time 自动调度。未运行不能推断调度中断，告警关闭不等于未核验。
            区分观察已有结果与执行正式批次。引用批次应注明批次号、范围和时间，分别说明场景全量与系统预警增量窗口。
            FAILED、未执行、SKIPPED 或无样本不得判正常，规则异常数量及差额可能重叠，不跨规则相加为资金损失。""";
    static final String MONITOR_GUIDE = """
            现行口径优先于旧指南。系统预警涵盖系统异常与慢 SQL，服务监测涵盖 XXL-JOB、MQ 等（ops_monitor_config）。
            业务监测场景、批次、结果依次见 ops_account_monitor_config、ops_account_reconcile_run、ops_account_reconcile_result。
            ACCOUNTING_INTEGRITY 以可配置的 ops_account_monitor_family / ops_account_monitor_check 和 func_call_sql 的 AI_* 模板为准，不能用旧 ops_account_rule_config 为空判定无规则。
            需要正式批次时，按下列业务线和环境选择 configId 调用 run_business_monitor，只依据实际回执报告执行结果。""";

    public AgentPlatformGuide(SysConfigService configs) {
        this.configs = configs;
    }

    String guide(List<AgentScope> scopes, Channel channel) {
        String configured = configs.findPlainValue(CONFIG_GROUP, CONFIG_KEY);
        boolean mcp = channel == Channel.CLI_WITH_MCP;
        String fallback = mcp ? FALLBACK : "未配置平台数据指南，必须说明数据来源限制，不得虚构查询。";
        StringBuilder guide = new StringBuilder(configured == null || configured.isBlank() ? fallback : configured.strip())
                .append('\n').append(MONITOR_LIMITS);
        if (!mcp) return guide.toString();

        guide.append('\n').append(MONITOR_GUIDE)
                .append("\n查库先用 describe_business_schema。DATABASE_VIEW 仅允许单个授权视图的显式列或 COUNT(*)，")
                .append("按 filterable 列做 AND 比较、按 sortable 列排序，可加 LIMIT。")
                .append("已隐藏的备注、密文和摘要不可还原，不得换目标或借日志补取原文。")
                .append("不得按掩码判断两个客户相同。查询被拒时说明限制，不得推断业务无数据。");
        if (monitors == null || scopes.isEmpty()) return guide.toString();
        // 配置按业务线查询一次，按该业务线授权的环境过滤后再查规则，不把不同业务线的环境混用。
        var environments = new LinkedHashMap<String, Set<String>>();
        for (var scope : scopes) {
            environments.computeIfAbsent(scope.businessLineCode(), ignored -> new LinkedHashSet<>()).add(scope.environmentCode());
        }
        for (var line : environments.entrySet()) {
            for (var config : monitors.listConfigs(line.getKey(), false)) {
                if (!line.getKey().equals(config.businessLineCode()) || !line.getValue().contains(config.environmentCode())) continue;
                boolean integrity = "ACCOUNTING_INTEGRITY".equals(config.scenarioType());
                guide.append("\n业务监测配置 ").append(config.id()).append(" / ").append(config.displayName())
                        .append(" / ").append(BusinessLineLabels.format(config.businessLineCode(), config.businessLineName()))
                        .append('/').append(config.environmentCode())
                        .append(" / 类型=").append(config.scenarioType()).append(" / 启用=").append(config.enabled())
                        .append(integrity ? " / 仅手动核验 / " + integrityRuleSummary(config) : " / 流程计数场景");
            }
        }
        return guide.toString();
    }

    /** REQ-7f26a063 §3.7：按配置统计生效规则并区分内置与自定义；无库存取时回退内置目录口径。 */
    private String integrityRuleSummary(AccountingMonitorConfigEntity config) {
        if (ruleInitializer != null) {
            var stats = ruleInitializer.stats(config.id());
            return "生效规则=" + stats.effectiveChecks() + "（启用规则组 " + stats.enabledFamilies() + "/"
                    + stats.totalFamilies() + "，自定义 " + stats.customFamilies() + "）";
        }
        int builtin = cn.aslight.workhub.service.ops.AccountingIntegrityCatalog.families(config.businessLineCode())
                .stream().mapToInt(family -> family.checks().size()).sum();
        return "内置规则=" + builtin;
    }
}
