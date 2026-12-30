package cn.aslight.workhub.model.ops;

import java.util.List;

/** 通报策略中可维护的生产复核标准。revision 在保存时表示编辑所用的基线版本。 */
public record PatrolSeverityStandard(int revision, Content content) {
    public record Content(String guidance, String riskGuidance, List<Level> levels) {}

    public record Level(String code, String label, String summary, String time, String likelihood,
                        List<Rule> rules) {}

    public record Rule(String id, String title, String basis, String note, String exclusion, Boolean enabled) {}
}
