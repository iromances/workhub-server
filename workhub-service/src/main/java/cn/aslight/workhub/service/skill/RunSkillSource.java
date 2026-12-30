package cn.aslight.workhub.service.skill;

import java.util.List;

/**
 * 运行来源自带的技能（REQ-e28a2785，Design 3.5 ①）。
 *
 * <p>有的一轮运行在开始时临时加选了技能，例如自动执行的测试轮次。由那个领域实现这个接口，员工运行开始前
 * 按「来源 + 来源编号」来问一次；没有来源自带技能就是空。技能领域不反过来依赖任何一个业务领域。</p>
 */
public interface RunSkillSource {
    /** 这个来源的技能是不是由我提供。 */
    boolean supports(String source);

    /** 这个来源编号对应的技能编号，例如轮次编号 → 这次执行加选的技能。查不到返回空列表。 */
    List<Long> skillIds(String sourceRef);
}
