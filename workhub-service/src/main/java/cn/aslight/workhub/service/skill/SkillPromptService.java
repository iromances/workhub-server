package cn.aslight.workhub.service.skill;

import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 给 AI 场景拼技能（REQ-e28a2785，Design 3.5 ①）。
 *
 * <p>引用了技能的场景在变量白名单里多一个 {@code skills}，提示词模板里留出 {@code ${skills}}。
 * 发起时把场景引用的、启用的技能拼成一段文本：每个技能带名称、什么时候用、正文；公司技能在前，
 * 发起人临时加选的私人技能接在后面。没有任何可用技能时是空串，不是 null——场景变量不能传 null。</p>
 */
@Service
public class SkillPromptService {
    private final SkillResolveService resolver;

    public SkillPromptService(SkillResolveService resolver) {
        this.resolver = resolver;
    }

    /** 场景的 {@code skills} 变量。 */
    public String forScene(String useCaseCode, List<Long> extraSkillIds, String operator) {
        return text(resolver.forScene(useCaseCode, extraSkillIds, operator));
    }

    /** 返回这一轮实际用到的技能个数，调用方据此在任务上记「本次没有用到技能」。 */
    public record Prompt(String skills, int count) {
    }

    public Prompt prompt(String useCaseCode, List<Long> extraSkillIds, String operator) {
        List<SkillResolveService.Resolved> resolved = resolver.forScene(useCaseCode, extraSkillIds, operator);
        return new Prompt(text(resolved), resolved.size());
    }

    /** 拼文本。纯函数，没有任何技能时返回空串。 */
    public static String text(List<SkillResolveService.Resolved> skills) {
        if (skills == null || skills.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (SkillResolveService.Resolved skill : skills) {
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append("## 技能：").append(skill.name()).append('\n');
            if (skill.description() != null && !skill.description().isBlank()) {
                out.append("什么时候用：").append(skill.description().strip()).append('\n');
            }
            out.append('\n').append(skill.bodyMd() == null ? "" : skill.bodyMd().strip()).append('\n');
        }
        return out.toString().stripTrailing();
    }
}
