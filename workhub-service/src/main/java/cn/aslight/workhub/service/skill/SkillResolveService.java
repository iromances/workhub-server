package cn.aslight.workhub.service.skill;

import cn.aslight.workhub.dao.skill.SkillMapper;
import cn.aslight.workhub.dao.skill.SkillVersionMapper;
import cn.aslight.workhub.model.skill.SkillEntity;
import cn.aslight.workhub.model.skill.SkillModels;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 运行时解析技能（REQ-e28a2785，Design 3.5 ①）：发起 AI 生成或员工运行之前，算出这一轮实际能用哪些技能。
 *
 * <p>规则：只取启用的。引用来的（AI 场景或员工绑定的）全算；临时加选的只能是公司技能，或者发起人自己的私人技能。
 * 停用的技能在这里就被滤掉，不用等模型或员工去读。</p>
 */
@Service
public class SkillResolveService {
    private final SkillMapper skills;
    private final SkillVersionMapper versions;
    private final List<RunSkillSource> runSources;

    /**
     * runSources 写成延迟解析：各个运行来源（例如测试自动执行）自己要用到本服务，这里若在构造时就把它们全建出来，
     * 就成了循环依赖，应用起不来（2026-12-25 发布 main 时发现）。真正用到它们都在一轮运行开始之后，那时早已建好。
     */
    public SkillResolveService(SkillMapper skills, SkillVersionMapper versions, @Lazy List<RunSkillSource> runSources) {
        this.skills = skills;
        this.versions = versions;
        this.runSources = runSources;
    }

    /** 一个可以用的技能：技能本身加它当前版本的正文。 */
    public record Resolved(Long id, String skillCode, String name, String description, String scope, String bodyMd) {
    }

    /** 某个 AI 场景引用的技能，加发起人临时加选的。 */
    @Transactional(readOnly = true)
    public List<Resolved> forScene(String useCaseCode, List<Long> extraSkillIds, String operator) {
        return resolve(skills.findEnabledByRef(SkillEntity.REF_AI_SCENE, useCaseCode), extraSkillIds, operator);
    }

    /** 某个数字员工绑定的技能，加这一次运行临时加选的。 */
    @Transactional(readOnly = true)
    public List<Resolved> forAgent(String agentId, List<Long> extraSkillIds, String operator) {
        return resolve(skills.findEnabledByRef(SkillEntity.REF_AGENT, agentId), extraSkillIds, operator);
    }

    /** 一轮员工运行能用的技能：员工绑定的，加这个运行来源自带的（由各领域通过 {@link RunSkillSource} 提供）。 */
    @Transactional(readOnly = true)
    public List<Resolved> forRun(String agentId, String source, String sourceRef, String operator) {
        List<Long> extra = new ArrayList<>();
        if (source != null && sourceRef != null) {
            for (RunSkillSource runSource : runSources) {
                if (runSource.supports(source)) extra.addAll(runSource.skillIds(sourceRef));
            }
        }
        return forAgent(agentId, extra, operator);
    }

    /** 只按编号取：轮次里记下的这次执行用到的技能。 */
    @Transactional(readOnly = true)
    public List<Resolved> forIds(List<Long> skillIds) {
        if (skillIds == null || skillIds.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (Long skillId : skillIds) {
            if (skillId != null) {
                ids.add(skillId);
            }
        }
        return ids.isEmpty() ? List.of() : withBodies(inInputOrder(ids, skills.findEnabledByIds(new ArrayList<>(ids))));
    }

    /** 查出来的按传入顺序排：轮次里记技能的顺序就是当时交给员工的顺序。 */
    private static List<SkillEntity> inInputOrder(LinkedHashSet<Long> ids, List<SkillEntity> found) {
        Map<Long, SkillEntity> byId = new HashMap<>();
        for (SkillEntity skill : found) {
            if (skill != null && skill.getId() != null) byId.put(skill.getId(), skill);
        }
        List<SkillEntity> ordered = new ArrayList<>();
        for (Long id : ids) {
            SkillEntity skill = byId.get(id);
            if (skill != null) ordered.add(skill);
        }
        return ordered;
    }

    /** 写盘用的整份 SKILL.md。 */
    public static String toFile(Resolved skill) {
        String description = skill.description() == null || skill.description().isBlank() ? skill.name() : skill.description();
        return SkillMarkdown.render(skill.skillCode(), description, skill.bodyMd());
    }

    List<Resolved> resolve(List<SkillEntity> referenced, List<Long> extraSkillIds, String operator) {
        List<SkillEntity> usable = new ArrayList<>(referenced);
        LinkedHashSet<Long> seen = new LinkedHashSet<>();
        for (SkillEntity skill : referenced) {
            seen.add(skill.getId());
        }
        if (extraSkillIds != null) {
            for (Long skillId : extraSkillIds) {
                if (skillId == null || !seen.add(skillId)) {
                    continue;
                }
                SkillEntity extra = skills.findById(skillId);
                // 私人技能只对它的作者生效；换一个人加选同一个编号，拿不到内容
                if (extra != null && extra.enabled() && (extra.company() || Objects.equals(operator, extra.getCreatedBy()))) {
                    usable.add(extra);
                }
            }
        }
        return usable.isEmpty() ? List.of() : withBodies(usable);
    }

    private List<Resolved> withBodies(List<SkillEntity> list) {
        List<Resolved> resolved = new ArrayList<>();
        for (SkillEntity skill : list) {
            SkillModels.Version body = skill.getCurrentVersionId() == null ? null : versions.findById(skill.getCurrentVersionId());
            resolved.add(new Resolved(skill.getId(), skill.getSkillCode(), skill.getName(), skill.getDescription(), skill.getScope(),
                    body == null || body.getBodyMd() == null ? "" : body.getBodyMd()));
        }
        return resolved;
    }
}
