package cn.aslight.workhub.service.skill;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-e28a2785 T-14：给 AI 场景拼的 skills 变量——每个技能带名称、什么时候用、正文；没有技能时是空串而不是 null。 */
class SkillPromptServiceTest {

    @Test
    void textListsEverySkillWithItsBodyInOrder() {
        List<SkillResolveService.Resolved> skills = List.of(
                new SkillResolveService.Resolved(1L, "testing-expert", "测试专家", "  评审的时候用  ", "COMPANY", "\n# 测试专家\n\n按清单看。\n"),
                new SkillResolveService.Resolved(2L, "my-notes", "我的笔记", "", "PERSONAL", "# 笔记"));

        String text = SkillPromptService.text(skills);

        assertEquals("## 技能：测试专家\n什么时候用：评审的时候用\n\n# 测试专家\n\n按清单看。\n"
                + "\n## 技能：我的笔记\n\n# 笔记", text, "顺序不变；没填「什么时候用」的不留空行；首尾空白去掉");
    }

    @Test
    void noSkillsGivesEmptyStringNeverNull() {
        assertEquals("", SkillPromptService.text(List.of()));
        assertEquals("", SkillPromptService.text(null));
    }
}
