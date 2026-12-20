package cn.aslight.workhub.service.ops;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 四档范围（REQ-8537152e v1.4）：从具体到宽泛依次是 业务线+环境、业务线+全部环境、全部业务线+环境、全部业务线+全部环境。 */
class PatrolScopesTest {

    @Test
    void candidatesGoFromTheMostSpecificScopeToTheWidest() {
        assertEquals(List.of(new PatrolScopes.Scope("BL000012", "PROD"), new PatrolScopes.Scope("BL000012", ""),
                new PatrolScopes.Scope("*", "PROD"), new PatrolScopes.Scope("*", "")),
                PatrolScopes.candidates("BL000012", "prod"), "环境统一成大写");
    }

    @Test
    void aDimensionThatIsAlreadyWideSkipsTheStepThatWouldRepeat() {
        assertEquals(List.of(new PatrolScopes.Scope("BL000012", ""), new PatrolScopes.Scope("*", "")),
                PatrolScopes.candidates("BL000012", " "), "全部环境：没有只差环境的那一档");
        assertEquals(List.of(new PatrolScopes.Scope("*", "PROD"), new PatrolScopes.Scope("*", "")),
                PatrolScopes.candidates("*", "PROD"), "全部业务线：没有只差业务线的那一档");
        assertEquals(List.of(new PatrolScopes.Scope("*", "")), PatrolScopes.candidates("*", null), "两维都是全部：只剩一档");
    }

    @Test
    void theAllLinesMarkerAndHowItIsDisplayed() {
        assertTrue(PatrolScopes.isAllLine("*"));
        assertFalse(PatrolScopes.isAllLine("BL000012"));
        assertFalse(PatrolScopes.isAllLine(null), "没有业务线编码不等于全部业务线");

        assertEquals("全部业务线", PatrolScopes.displayName("*", null));
        assertEquals("全部业务线", PatrolScopes.displayName("*", "测试业务线"), "通配的行不显示某一条业务线的名字");
        assertEquals("测试业务线", PatrolScopes.displayName("BL000012", "测试业务线"));
        assertEquals("BL000012", PatrolScopes.displayName("BL000012", null), "没有名字时显示编码");
        assertEquals("BL000012", PatrolScopes.displayName("BL000012", " "), "没有名字时显示编码");

        assertEquals("全部业务线", PatrolScopes.label("*"), "提示语里对这个范围的称呼");
        assertEquals("该业务线", PatrolScopes.label("BL000012"));
    }
}
