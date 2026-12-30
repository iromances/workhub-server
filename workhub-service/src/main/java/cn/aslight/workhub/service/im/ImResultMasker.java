package cn.aslight.workhub.service.im;

import cn.aslight.workhub.service.mcp.McpExternalOutputMasker;
import org.springframework.stereotype.Component;

/**
 * 交回接入平台的结果脱敏与截断（REQ-f28567e3，Design 3.6「交回结果」）。
 *
 * <p>脱敏不看强制脱敏开关：手机号、身份证、银行卡、邮箱、凭据片段和管理员在治理配置里加的额外规则始终生效。
 * 以左花括号或左方括号开头的结果先加一行说明再脱敏，不解析成 JSON 重新排版，群里看到的就是数字员工给出的原文。
 *
 * <p>先脱敏后截断：截断后的半截手机号不再被规则认出来，所以顺序不能反，交回时用 {@link #maskAndTruncate}。
 */
@Component
public class ImResultMasker {

    /** 结果超过上限时加在末尾的提示。 */
    public static final String TRUNCATION_NOTICE = "（内容过长已截断，完整内容见 WorkHub 数字员工的对话记录）";
    /** 加在 JSON 样式文本前面的说明。 */
    public static final String JSON_NOTICE = "（以下为原始文本，未做格式调整）";

    private final McpExternalOutputMasker masker;

    public ImResultMasker(McpExternalOutputMasker masker) {
        this.masker = masker;
    }

    /** 脱敏任意文本。空白原样返回；以 {@code {} 或 {@code [} 开头的先加一行说明。 */
    public String mask(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String body = startsWithJson(text) ? JSON_NOTICE + "\n" + text : text;
        return masker.maskTextAlways(body);
    }

    /**
     * 截到 maxLength 个字符以内（按 Java 的字符数算）。超出的部分去掉并在末尾加提示，加上提示后的总长不超过 maxLength；
     * 没有超过的不变。上限小到放不下提示时只截断、不加提示。
     */
    public String truncate(String text, int maxLength) {
        if (maxLength <= 0) {
            throw new IllegalArgumentException("字符上限必须大于 0");
        }
        if (text == null || text.length() <= maxLength) {
            return text;
        }
        if (maxLength <= TRUNCATION_NOTICE.length()) {
            return cut(text, maxLength);
        }
        return cut(text, maxLength - TRUNCATION_NOTICE.length()) + TRUNCATION_NOTICE;
    }

    /** 交回接入平台前的处理：先脱敏，再截到 maxLength。 */
    public String maskAndTruncate(String text, int maxLength) {
        return truncate(mask(text), maxLength);
    }

    /** 第一个非空白字符是不是 { 或 [。 */
    private static boolean startsWithJson(String text) {
        for (int index = 0; index < text.length(); index++) {
            char symbol = text.charAt(index);
            if (!Character.isWhitespace(symbol)) {
                return symbol == '{' || symbol == '[';
            }
        }
        return false;
    }

    /** 不从代理对（如 emoji）中间切开。 */
    private static String cut(String text, int length) {
        int end = Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length;
        return text.substring(0, end);
    }
}
