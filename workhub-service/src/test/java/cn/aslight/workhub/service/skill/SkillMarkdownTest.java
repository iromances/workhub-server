package cn.aslight.workhub.service.skill;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-e28a2785 T-12 边界：粘贴一份带文件头的 SKILL.md 能正确剥掉文件头；写盘时文件头的 name 等于技能编码。 */
class SkillMarkdownTest {

    @Test
    void parsesHeaderAndKeepsBodyAfterIt() {
        SkillMarkdown.Parsed parsed = SkillMarkdown.parse(
                "---\r\nname: test-case-review\r\ndescription: 评审用例的时候用\r\n---\r\n\r\n# 用例评审\r\n\r\n看三件事。\r\n");

        assertTrue(parsed.hasHeader());
        assertEquals("test-case-review", parsed.name());
        assertEquals("评审用例的时候用", parsed.description());
        assertEquals("# 用例评审\n\n看三件事。", parsed.bodyMd(), "文件头不要进正文；换行统一成 \\n");
    }

    @Test
    void headerValuesMayBeQuotedOrContinueOnIndentedLines() {
        assertEquals("a: b", SkillMarkdown.parse("---\nname: x\ndescription: \"a: b\"\n---\n正文").description());
        assertEquals("第一行 第二行", SkillMarkdown.parse("---\nname: x\ndescription: 第一行\n  第二行\n---\n正文").description());
        assertEquals("", SkillMarkdown.parse("---\nname: x\n---\n正文").description(), "没有 description 就是空串");
    }

    @Test
    void bodyWithoutHeaderIsKeptWhole() {
        String body = "# 测试用例编写\n\n---\n\n下面是分节。";

        SkillMarkdown.Parsed parsed = SkillMarkdown.parse(body);

        assertFalse(parsed.hasHeader());
        assertEquals("", parsed.name());
        assertEquals(body, parsed.bodyMd(), "正文开头画分隔线是常见写法，不能被当成文件头");
    }

    @Test
    void headerMustContainKeyValues() {
        assertFalse(SkillMarkdown.parse("---\n# 标题\n---\n正文").hasHeader(), "只有一行标题的不是文件头");
        assertFalse(SkillMarkdown.parse("---\nname: x\n没写冒号的一行\n---\n正文").hasHeader(), "夹着不是「键: 值」的行就不是文件头");
        assertFalse(SkillMarkdown.parse("---\nname: x\n正文没闭合").hasHeader(), "没有结束标记就整份当正文");
        assertEquals("", SkillMarkdown.parse(null).bodyMd());
    }

    @Test
    void renderPutsSkillCodeInHeaderAndRoundTrips() {
        String text = SkillMarkdown.render("testing-expert", "什么时候用: 有冒号的时候", "# 正文\n\n第二段");

        assertTrue(text.startsWith("---\nname: testing-expert\ndescription: \"什么时候用: 有冒号的时候\"\n---\n\n# 正文\n\n第二段\n"));
        SkillMarkdown.Parsed parsed = SkillMarkdown.parse(text);
        assertEquals("testing-expert", parsed.name());
        assertEquals("什么时候用: 有冒号的时候", parsed.description());
        assertEquals("# 正文\n\n第二段", parsed.bodyMd());

        assertEquals("---\nname: a\ndescription: 多行 并成 一行\n---\n\n正文\n",
                SkillMarkdown.render("a", " 多行\n  并成\n一行 ", "正文\n"), "不危险的描述不加引号，换行并成空格");
    }

    @Test
    void codeIsLowercaseWordsJoinedByHyphens() {
        assertTrue(SkillMarkdown.isValidCode("test-case-review"));
        assertTrue(SkillMarkdown.isValidCode("a1"));
        assertFalse(SkillMarkdown.isValidCode("Test-Case"));
        assertFalse(SkillMarkdown.isValidCode("-leading"));
        assertFalse(SkillMarkdown.isValidCode("double--hyphen"));
        assertFalse(SkillMarkdown.isValidCode("中文"));
        assertFalse(SkillMarkdown.isValidCode("a".repeat(65)));
        assertFalse(SkillMarkdown.isValidCode(null));
    }

    @Test
    void hashChangesOnlyWhenBodyChanges() {
        assertEquals(SkillMarkdown.hash("# 正文"), SkillMarkdown.hash("# 正文"));
        assertNotEquals(SkillMarkdown.hash("# 正文"), SkillMarkdown.hash("# 正文 "));
        assertEquals(64, SkillMarkdown.hash("").length());
    }
}
