package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.model.ops.PatrolSeverityStandard.Automatic;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard.Content;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard.ImpactRow;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard.Level;
import cn.aslight.workhub.model.ops.grading.PatrolGrade;
import cn.aslight.workhub.model.ops.grading.PatrolRisk.Fact;
import cn.aslight.workhub.model.ops.grading.PatrolRisk.Impact;
import cn.aslight.workhub.model.ops.grading.PatrolRisk.Likelihood;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.function.UnaryOperator;

/** 只允许选择等级、已有条款或待核实。条件和启停同版保存，停用时保留配置以便追溯。 */
final class PatrolAutomaticRules {
    private PatrolAutomaticRules() {}

    static Automatic validate(Automatic input, List<Level> levels) {
        if (input == null) return null;
        var ids = new HashSet<String>();
        for (var level : levels) for (var rule : level.rules()) ids.add(rule.id());
        if (input.computedOnly() == null || !ids.containsAll(input.computedOnly())) {
            throw new IllegalArgumentException("请核对仅由结构化事实判定的条款编号");
        }
        return map(input, input.computedOnly(), value -> {
            if (!PatrolGrade.ranked(value) && !"VERIFY".equals(value) && !ids.contains(value)) {
                throw new IllegalArgumentException("自动判级结果须选择现有条款、P0 至 P3 或待核实");
            }
            return value;
        });
    }

    /** 读取指引时移除已停用的条款引用，和服务端命中逻辑一致。 */
    static Automatic active(Automatic input, List<Level> levels) {
        if (input == null) return null;
        var disabled = new HashSet<String>();
        for (var level : levels) for (var rule : level.rules()) if (!rule.enabled()) disabled.add(rule.id());
        if (disabled.isEmpty()) return input;
        var computedOnly = input.computedOnly().stream().filter(id -> !disabled.contains(id)).collect(Collectors.toSet());
        return map(input, computedOnly, value -> disabled.contains(value) ? "VERIFY" : value);
    }

    /** 兼容旧版查阅端。时间和概率说明由生效条件生成，避免修改窗口后仍展示旧门槛。 */
    static Content describe(Content content) {
        var auto = active(content.automatic(), content.levels());
        if (auto == null) return content;
        var levels = new ArrayList<Level>();
        for (var level : content.levels()) {
            String code = level.code();
            var times = new ArrayList<String>();
            var chances = new ArrayList<String>();
            for (var impact : Impact.values()) {
                var row = auto.impacts().get(impact);
                var windows = new ArrayList<String>();
                if (row.due().startsWith(code)) windows.add("已到最晚启动时间");
                if (row.soon().startsWith(code)) windows.add("剩余 1 秒至 " + auto.windowMinutes() + " 分钟");
                if (row.later().startsWith(code)) windows.add("剩余超过 " + auto.windowMinutes() + " 分钟");
                if (!windows.isEmpty()) times.add(impact.label + "影响，" + String.join("或", windows));
                var matches = new ArrayList<String>();
                for (var chance : Likelihood.values()) {
                    if (!row.likelihood().get(chance).startsWith(code)) continue;
                    boolean special = impact == Impact.CATASTROPHIC && chance == Likelihood.EXTREME;
                    matches.add(special ? "极高且无独立迫近证据" : chance.label);
                }
                if (!matches.isEmpty()) chances.add(impact.label + "影响，概率为" + String.join("、", matches));
            }
            if (auto.imminent().startsWith(code)) chances.add("灾难性影响，概率极高且有独立迫近证据");
            levels.add(new Level(code, level.label(), level.summary(),
                    times.isEmpty() ? "本级没有启用的时间条件。" : String.join("。", times) + "。",
                    chances.isEmpty() ? "本级没有启用的概率条件。" : String.join("。", chances) + "。",
                    level.rules()));
        }
        return new Content(content.guidance(), content.riskGuidance(), levels, content.automatic());
    }

    private static Automatic map(Automatic input, Set<String> computedOnly, UnaryOperator<String> target) {
        Number window = input.windowMinutes();
        if (window == null || window.doubleValue() != window.intValue() || window.intValue() < 1
                || window.intValue() > 525600) {
            throw new IllegalArgumentException("判级时间窗口应为 1 至 525600 的整数分钟");
        }
        var facts = new EnumMap<Fact, String>(Fact.class);
        for (var fact : Fact.values()) facts.put(fact, target.apply(required(input.facts(), fact)));
        var impacts = new EnumMap<Impact, ImpactRow>(Impact.class);
        for (var impact : Impact.values()) {
            var row = required(input.impacts(), impact);
            var likelihood = new EnumMap<Likelihood, String>(Likelihood.class);
            for (var chance : Likelihood.values()) likelihood.put(chance, target.apply(required(row.likelihood(), chance)));
            impacts.put(impact, new ImpactRow(target.apply(row.actual()), target.apply(row.due()), target.apply(row.soon()),
                    target.apply(row.later()), likelihood));
        }
        return new Automatic(window.intValue(), computedOnly, target.apply(input.imminent()),
                target.apply(input.improvement()), facts, impacts);
    }

    private static <K, V> V required(Map<K, V> table, K key) {
        if (table == null || table.get(key) == null) throw new IllegalArgumentException("缺少自动判级条件 " + key);
        return table.get(key);
    }
}
