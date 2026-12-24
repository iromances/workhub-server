package cn.aslight.workhub.service.im;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** REQ-f28567e3 T-09：认出群内切换模型的指令「/模型 名称」（Design 3.6「群内切换模型」）。 */
class ImModelCommandTest {

    @Test
    void theMentionCanBeBeforeOrAfterTheCommandAndIsNotPartOfTheName() {
        assertEquals("glm-5.4", ImModelCommand.parse("@石浩分身 /模型 glm-5.4").orElseThrow().name());
        assertEquals("glm-5.4", ImModelCommand.parse("/模型 glm-5.4 @石浩分身").orElseThrow().name());
        assertEquals("GLM 5.4", ImModelCommand.parse("@石浩分身\u3000/模型\u3000GLM  5.4").orElseThrow().name(),
                "全角空格、连续空格都当分隔，模型名里的空格保留一个");
        assertEquals("x", ImModelCommand.parse("@石浩分身 @王五 /模型 x @群机器人").orElseThrow().name(),
                "前后多个 @ 都不算指令内容");
    }

    @Test
    void theNameMayBeEmptyButTheMessageMustStartWithTheCommand() {
        assertTrue(ImModelCommand.parse("@石浩分身 /模型").orElseThrow().unnamed());
        assertTrue(ImModelCommand.parse("/模型 ").orElseThrow().unnamed());
        assertTrue(ImModelCommand.parse("帮我查一下 /模型 glm-5.4").isEmpty(), "不是以指令开头的就是普通提问");
        assertTrue(ImModelCommand.parse("@石浩分身 /模型glm-5.4").isEmpty(), "指令后面要隔着空白");
        assertTrue(ImModelCommand.parse("@石浩分身 ／模型 glm-5.4").isEmpty(), "全角斜杠不认");
        assertTrue(ImModelCommand.parse("@石浩分身 /model glm-5.4").isEmpty(), "只认中文指令");
        assertTrue(ImModelCommand.parse("@石浩分身 在吗").isEmpty());
        assertTrue(ImModelCommand.parse(null).isEmpty());
        assertTrue(ImModelCommand.parse("  ").isEmpty());
        assertFalse(ImModelCommand.parse("/模型 glm-5.4").orElseThrow().unnamed());
    }
}
