package cn.aslight.workhub.model.ops;

import cn.aslight.workhub.model.ops.grading.PatrolRisk.Fact;
import cn.aslight.workhub.model.ops.grading.PatrolRisk.Impact;
import cn.aslight.workhub.model.ops.grading.PatrolRisk.Likelihood;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 通报策略中自动判级和巡检复核共用的标准。revision 在保存时表示编辑所用的基线版本。 */
public record PatrolSeverityStandard(int revision, Content content) {
    public record Content(String guidance, String riskGuidance, List<Level> levels, Automatic automatic) {
        public Content(String guidance, String riskGuidance, List<Level> levels) {
            this(guidance, riskGuidance, levels, null);
        }
    }

    /** 每个结果为 P0 至 P3、具体条款编号或 VERIFY（待核实）。窗口只影响判级，不改变工单处置时限。 */
    public record Automatic(Number windowMinutes, Set<String> computedOnly, String imminent, String improvement,
                            Map<Fact, String> facts, Map<Impact, ImpactRow> impacts) {}

    public record ImpactRow(String actual, String due, String soon, String later, Map<Likelihood, String> likelihood) {}

    public String version() { return "V" + revision; }

    public record Level(String code, String label, String summary, String time, String likelihood,
                        List<Rule> rules) {}

    public record Rule(String id, String title, String basis, String note, String exclusion, Boolean enabled) {}
}
