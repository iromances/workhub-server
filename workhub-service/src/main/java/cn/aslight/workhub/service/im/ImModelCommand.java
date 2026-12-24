package cn.aslight.workhub.service.im;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 群内切换模型的指令（REQ-f28567e3，Design 3.6「群内切换模型」）：触发消息去掉 @ 的部分之后以「/模型」开头，后面跟模型名称。
 * 名称可以是空的，这时是用法不对，由处理方回用法说明。
 *
 * @param name 主人在指令里写的模型名称，去掉首尾空白；多个词用单个空格连接（模型名里可以带空格）
 */
record ImModelCommand(String name) {

    static final String KEYWORD = "/模型";
    /** 词与词之间的分隔：ASCII 空白和各种 Unicode 空格（全角空格、窄空格等都算）。 */
    private static final Pattern SEPARATORS = Pattern.compile("[\\s\\p{Z}]+");

    /** 触发消息是这个指令时返回它，不是的返回空。@ 的部分（以 @ 开头的词）不算指令内容，放在前面、后面都一样。 */
    static Optional<ImModelCommand> parse(String triggerText) {
        if (triggerText == null || triggerText.isBlank()) return Optional.empty();
        List<String> words = new ArrayList<>();
        for (String word : SEPARATORS.split(triggerText.strip())) {
            if (!word.isEmpty() && !word.startsWith("@")) words.add(word);
        }
        if (words.isEmpty() || !KEYWORD.equals(words.getFirst())) return Optional.empty();
        return Optional.of(new ImModelCommand(String.join(" ", words.subList(1, words.size()))));
    }

    /** 名称是不是空的（只有「/模型」三个字）。 */
    boolean unnamed() {
        return name == null || name.isBlank();
    }
}
