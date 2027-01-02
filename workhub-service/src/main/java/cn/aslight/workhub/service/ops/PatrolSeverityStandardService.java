package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.PatrolSeverityStandardMapper;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard.Content;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard.Level;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard.Rule;
import cn.aslight.workhub.service.ops.grading.PatrolException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 自动判级、人工复核及巡检员工每次读同一已提交的标准，历史判级依据保留原版本。 */
@Service
public class PatrolSeverityStandardService {
    public static final String GUIDE_PATH = "patrol/severity-standard";
    private static final List<String> CODES = List.of("P0", "P1", "P2", "P3");
    private static final String CONFLICT = "分级标准已被其他人更新，请重新加载后再编辑";
    private final PatrolSeverityStandardMapper versions;
    private final PatrolConfigAudit audit;
    private final ObjectMapper json;

    public PatrolSeverityStandardService(PatrolSeverityStandardMapper versions, PatrolConfigAudit audit, ObjectMapper json) {
        this.versions = versions;
        this.audit = audit;
        this.json = json;
    }

    public PatrolSeverityStandard current() {
        var row = versions.latest();
        if (row == null) throw new IllegalStateException("分级标准尚未初始化");
        var content = json.readValue(row.contentJson(), Content.class);
        return new PatrolSeverityStandard(row.revision(), PatrolAutomaticRules.describe(content));
    }

    /** 不把停用的条款、审计人或历史版本传给巡检员工。只读工具每次调用都读取最新提交的版本。 */
    public String guide() {
        var standard = current();
        var content = standard.content();
        var levels = content.levels().stream()
                .map(level -> new Level(level.code(), level.label(), level.summary(), level.time(), level.likelihood(),
                        level.rules().stream().filter(Rule::enabled).toList()))
                .toList();
        // 已发布的自由文本中可能仍引用后来停用的编号，不能把交叉引用算作有效条款。
        boolean hasInactive = content.levels().stream().flatMap(level -> level.rules().stream()).anyMatch(rule -> !rule.enabled());
        String guidance = hasInactive
                ? "仅可命中各级 rules 列出的条款。文中引用的其他编号不生效。\n" + content.guidance()
                : content.guidance();
        var live = new Content(guidance, content.riskGuidance(), levels,
                PatrolAutomaticRules.active(content.automatic(), content.levels()));
        return json.writeValueAsString(new PatrolSeverityStandard(standard.revision(), live));
    }

    @Transactional
    public PatrolSeverityStandard save(PatrolSeverityStandard request, String operator) {
        if (request == null || request.revision() < 1 || request.content() == null) {
            throw new IllegalArgumentException("请提交分级标准和编辑时的版本号");
        }
        var before = current();
        if (before.revision() != request.revision()) throw PatrolException.conflict(CONFLICT);
        Content content = PatrolAutomaticRules.describe(validate(request.content(), before.content()));
        if (content.equals(before.content())) return before;
        String encoded = json.writeValueAsString(content);
        // 修改前后快照保存在既有 TEXT 审计列中，按 UTF-8 字节限制，避免截断。
        if (encoded.getBytes(StandardCharsets.UTF_8).length > 48 * 1024) {
            throw new IllegalArgumentException("分级标准总大小超出 48 KB，请精简规则说明");
        }
        int next = before.revision() + 1;
        try {
            versions.append(next, encoded, operator);
        } catch (DuplicateKeyException concurrentSave) {
            throw PatrolException.conflict(CONFLICT);
        }
        audit.record(operator, "UPDATE", "PATROL_SEVERITY_STANDARD", next, audit.snapshot(before.content()), encoded);
        return new PatrolSeverityStandard(next, content);
    }

    private Content validate(Content input, Content current) {
        if (input.levels() == null || input.levels().size() != CODES.size()) {
            throw new IllegalArgumentException("分级标准须包含 P0 至 P3 四个级别");
        }
        var levels = new ArrayList<Level>();
        for (int i = 0; i < CODES.size(); i++) {
            String code = CODES.get(i);
            var level = input.levels().get(i);
            if (level == null || !code.equals(level.code())) {
                throw new IllegalArgumentException("级别编号必须依次为 P0、P1、P2、P3");
            }
            var prior = current.levels().get(i);
            if (current.automatic() != null && (!prior.time().equals(level.time()) || !prior.likelihood().equals(level.likelihood()))) {
                throw new IllegalArgumentException("时间与概率说明已由自动判级条件生成，请在自动判级中编辑");
            }
            var rules = validateRules(code, level.rules(), prior.rules().size());
            levels.add(new Level(code, required(level.label(), code + " 名称", 16),
                    required(level.summary(), code + " 说明", 500),
                    required(level.time(), code + " 可预测失效时间规则", 800),
                    required(level.likelihood(), code + " 概率规则", 800), rules));
        }
        // 兼容只编辑原有文字条款的客户端，缺省时保留本次读取到的条件。
        var automatic = input.automatic() == null ? current.automatic() : input.automatic();
        return new Content(required(input.guidance(), "判定原则", 1000),
                required(input.riskGuidance(), "非任务风险说明", 1000), levels, PatrolAutomaticRules.validate(automatic, levels));
    }

    private List<Rule> validateRules(String code, List<Rule> input, int previousCount) {
        if (input == null || input.size() < previousCount || input.size() > 99) {
            throw new IllegalArgumentException(code + " 已有条款只能停用，编号最多到 99");
        }
        var rules = new ArrayList<Rule>();
        for (int i = 0; i < input.size(); i++) {
            String id = String.format(Locale.ROOT, "%s-%02d", code, i + 1);
            var rule = input.get(i);
            if (rule == null || !id.equals(rule.id()) || rule.enabled() == null) {
                throw new IllegalArgumentException("请保留原编号并提供启用状态，当前应为 " + id);
            }
            rules.add(new Rule(id, required(rule.title(), id + " 判定条件", 160),
                    required(rule.basis(), id + " 判定依据", 1200),
                    text(rule.note(), id + " 补充说明", 1200),
                    text(rule.exclusion(), id + " 排除情形", 1200), rule.enabled()));
        }
        if (rules.stream().noneMatch(Rule::enabled)) {
            throw new IllegalArgumentException(code + " 至少保留一条启用的规则");
        }
        return rules;
    }

    private String required(String value, String field, int max) {
        String result = text(value, field, max);
        if (result.isEmpty()) throw new IllegalArgumentException(field + " 不能为空");
        return result;
    }

    private String text(String value, String field, int max) {
        String result = value == null ? "" : value.strip();
        if (result.length() > max) throw new IllegalArgumentException(field + " 最多 " + max + " 个字符");
        return result;
    }
}
