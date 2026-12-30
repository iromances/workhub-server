package cn.aslight.workhub.service.ops.signal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * REQ-8537152e 日志类信号的指纹（Design §2.6）。只用 JDK，离线回放脚本直接复用这一份实现。
 *
 * <pre>
 * 指纹 = SHA-256(服务 + 环境 + 顶层异常 + 根因异常 + 消息模板 + 第一个应用帧)
 * 没有堆栈时：顶层异常、根因异常、应用帧 三项换成 logger
 * 按任务归并的来源（REQ-c7c6b289）：末尾再加任务；其余来源没有这一项，拼接串与以前逐字相同
 * </pre>
 *
 * 消息模板把每次都不一样的部分换成占位符。替换顺序是先具体后一般：先网址与路径，再标识、时间、数字、长单号，
 * 最后是过长的引号内容；带含义的短标识（如 ERR_1001、ACCT_BALANCE_NOT_ENOUGH）不替换。
 *
 * 帧名只留“类名.方法名”，并且都截到第一个 $ 之前：编译器插入的内部类编号、Lambda 编号和探针织入的后缀
 * （如 payment$original$O5xXtOit）每次部署或启动都可能变，留在指纹里会让同一处代码被当成多个问题。
 */
public final class SignalFingerprint {
    /** 只解析堆栈的前这么多行。 */
    static final int MAX_STACK_LINES = 40;
    /** 消息模板参与哈希前的长度上限。 */
    static final int MAX_TEMPLATE_LENGTH = 500;
    /** 顶层异常消息参与模板计算的长度上限；根因消息另有上限。 */
    static final int MAX_RAW_MESSAGE = 2000;
    static final int MAX_RAW_CAUSE_MESSAGE = 600;
    private static final String SEPARATOR = "\u0001";
    private static final String CAUSE_JOIN = " <= ";
    private static final Pattern FRAME = Pattern.compile("^\\s*at\\s+(?:(?:app|boot|platform)//)?([\\w$.]+)(?:/[\\w.$]+)?\\.([\\w$<>|]+)\\(.*\\)\\s*$");
    private static final Pattern CAUSED_BY = Pattern.compile("^(?:Caused by:\\s*)+([\\w$.]+)(?::|$)");
    private static final Pattern EXCEPTION_LINE = Pattern.compile("^([\\w$.]+)(?::|\\s|$)");
    /** 带含义的短标识：字母与下划线组合成的编码，如 ERR_1001、ACCT_BALANCE_NOT_ENOUGH。带连字符的不算，免得把线程名整段保护起来。 */
    private static final Pattern CODE_LIKE = Pattern.compile("(?<![\\w$-])[A-Za-z][A-Za-z0-9]*(?:_[A-Za-z0-9]+)+");
    private static final Pattern URL = Pattern.compile("https?://[^\\s\"'<>]+|www\\.[^\\s\"'<>]+");
    /** 文件路径与类资源路径（如 MyBatis 提示里的 com/amp/order/mapper/OrderMapper.xml）。 */
    private static final Pattern PATH = Pattern.compile("(?:[A-Za-z]:\\\\|/)[\\w.-]*(?:[\\\\/][\\w.-]+)+|[\\w]+(?:/[\\w.-]+){2,}");
    private static final Pattern UUID = Pattern.compile("(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b");
    /** 0x 开头的十六进制数。 */
    private static final Pattern HEX_PREFIXED = Pattern.compile("(?i)\\b0x[0-9a-f]+");
    /** 8 位以上、同时含数字与 a–f 字母的十六进制串：会话 ID、请求 ID、线程 ID 的哈希。纯数字不算，留给数字规则。 */
    private static final Pattern HEX_WITH_DIGIT = Pattern.compile("(?i)\\b(?=[0-9a-f]*\\d)(?=[0-9a-f]*[a-f])[0-9a-f]{8,}\\b");
    /** 16 位以上、含 a–f 字母的十六进制串：MD5 之类的摘要。 */
    private static final Pattern HEX_LONG = Pattern.compile("(?i)\\b(?=[0-9a-f]*[a-f])[0-9a-f]{16,}\\b");
    private static final Pattern IPV4 = Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b");
    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+");
    private static final Pattern DATE_TIME = Pattern.compile(
            "\\b\\d{4}[-/.](?:\\d{1,2}[-/.])\\d{1,2}(?:[T ]\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\.\\d{1,9})?)?(?:Z|[+-]\\d{2}:?\\d{2})?\\b"
                    + "|\\b\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\.\\d{1,9})?\\b");
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final Pattern LONG_ALNUM = Pattern.compile("(?=[A-Za-z0-9]*\\d)(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{16,}");
    /** 过长的引号内容。前后都不能紧挨着字母数字，免得把“前一个引号的结尾到后一个引号的开头”这一段误当成引号内容。 */
    private static final Pattern LONG_QUOTED = Pattern.compile(
            "(?<!\\w)\"[^\"]{24,}\"(?!\\w)|(?<!\\w)'[^']{24,}'(?!\\w)|(?<!\\w)`[^`]{24,}`(?!\\w)");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    /** 没有配置本方包名时，用来排除框架帧的包前缀。 */
    private static final List<String> FRAMEWORK_PACKAGES = List.of(
            "java.", "javax.", "jakarta.", "sun.", "jdk.", "org.springframework", "org.apache", "org.hibernate", "org.mybatis",
            "org.thymeleaf", "org.elasticsearch", "org.aspectj", "org.jboss", "org.eclipse", "org.glassfish", "org.quartz",
            "org.slf4j", "org.redisson", "org.amqp", "org.mybatis.spring", "io.netty", "io.undertow", "io.lettuce", "io.jsonwebtoken",
            "reactor.", "com.alibaba", "com.baomidou", "com.zaxxer", "com.sun", "com.fasterxml", "feign.", "okhttp3.", "okhttp.",
            "cn.hutool", "lombok.", "com.rabbitmq", "com.corundumstudio", "net.", "kafka.", "p6spy.", "com.github.pagehelper",
            "org.codehaus", "ch.qos", "com.mchange", "com.google", "org.slf4j", "org.graalvm", "org.noear", "com.tngtech",
            "com.zaxxer.hikari", "io.micrometer", "org.bouncycastle", "org.jasypt", "com.nimbusds", "org.ini4j", "com.jcraft",
            "org.yaml", "com.googlecode", "org.hdrhistogram", "org.LatencyUtils", "com.tencent", "com.aliyun", "com.alipay",
            "org.apache.http", "io.seata", "com.ctrip", "org.linlin", "com.xuxueli", "org.tt", "com.google.protobuf",
            "com.alibaba.nacos", "com.alibaba.cloud", "com.alibaba.druid", "com.alibaba.fastjson", "com.alibaba.dubbo");

    private final List<String> appPackages;
    private final boolean excludeFrameworks;

    /**
     * @param appPackages 本方代码的包名前缀，用来从堆栈里找第一个应用帧。为空时改用排除法：第一个不属于常见框架包的帧算应用帧。
     */
    public SignalFingerprint(List<String> appPackages) {
        this.appPackages = appPackages == null ? List.of() : appPackages.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        this.excludeFrameworks = this.appPackages.isEmpty();
    }

    /**
     * 一条日志类信号的输入。errorType、stackTrace、message、logger 都可以为空。
     * subject 是“任务”一类的归并单位（REQ-c7c6b289）：只有按任务归并的来源有值，有值时参与指纹；其余来源留空，指纹与以前相同。
     */
    public record Input(String service, String environment, String errorType, String stackTrace, String message, String logger, String subject) {
        public Input(String service, String environment, String errorType, String stackTrace, String message, String logger) {
            this(service, environment, errorType, stackTrace, message, logger, null);
        }
    }

    /** 指纹的各个组成部分，供页面展示与排查归并问题；最后由它们算出指纹。subject 为空表示这个来源不按任务归并。 */
    public record Parts(String service, String environment, String topException, String rootCause, String appFrame,
                        String logger, String messageTemplate, boolean fromStack, String subject) {
    }

    /** 追加替换：对指定 logger 或异常类的消息模板再执行一组正则替换；fixedTemplate 不为空时直接用它当消息模板。 */
    public record MergeRule(String matchType, String matchValue, List<String[]> extraReplacements, String fixedTemplate) {
    }

    public String of(Input input, List<MergeRule> mergeRules) {
        return hash(parts(input, mergeRules));
    }

    /** 已经拆好各个部分时直接算指纹，与 {@link #of} 的结果一致。 */
    public String of(Parts parts) {
        return hash(parts);
    }

    public Parts parts(Input input, List<MergeRule> mergeRules) {
        List<String> stack = stackLines(input.stackTrace());
        ParsedStack parsed = parse(stack);
        String top = firstNonBlank(input.errorType(), parsed.topException());
        String root = parsed.rootException() != null ? parsed.rootException() : top;
        List<MergeRule> rules = rulesFor(mergeRules, input.logger(), top);
        String template = fixedTemplate(rules);
        if (template == null) template = messageTemplate(rawMessage(parsed.messages(), input.message()), rules);
        String subject = subjectOf(input);
        if (stack.isEmpty()) {
            return new Parts(input.service(), input.environment(), null, null, null, input.logger(), template, false, subject);
        }
        String frame = parsed.firstAppFrame(appPackages, excludeFrameworks);
        return new Parts(input.service(), input.environment(), top, root, frame, null, template, true, subject);
    }

    /** 基数超限时的降级指纹：只按“异常 + 应用帧”归并，不看消息模板。 */
    public String degraded(Input input) {
        List<String> stack = stackLines(input.stackTrace());
        ParsedStack parsed = parse(stack);
        String top = firstNonBlank(input.errorType(), parsed.topException());
        String root = parsed.rootException() != null ? parsed.rootException() : top;
        return hash(new Parts(input.service(), input.environment(), top, root, parsed.firstAppFrame(appPackages, excludeFrameworks), null, null, true,
                subjectOf(input)));
    }

    /** 任务成分为空白时按没有处理。 */
    private static String subjectOf(Input input) {
        return input.subject() == null || input.subject().isBlank() ? null : input.subject().strip();
    }

    private static String hash(Parts parts) {
        String joined = String.join(SEPARATOR,
                safe(parts.service()), safe(parts.environment()), safe(parts.topException()), safe(parts.rootCause()),
                safe(parts.messageTemplate()), safe(parts.appFrame()), parts.fromStack() ? "1" : "0", safe(parts.logger()));
        // 任务成分只在有值时追加：其余来源的拼接串与以前逐字相同，指纹不变
        if (parts.subject() != null) joined = joined + SEPARATOR + safe(parts.subject());
        return HexFormat.of().formatHex(sha256(joined.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private static List<String> stackLines(String stackTrace) {
        List<String> lines = new ArrayList<>();
        if (stackTrace == null || stackTrace.isBlank()) return lines;
        for (String line : stackTrace.split("\\R")) {
            if (line.isBlank()) continue;
            lines.add(line);
            if (lines.size() >= MAX_STACK_LINES) break;
        }
        return lines;
    }

    /**
     * 解析堆栈。首行（到第一个帧为止）是顶层异常及其消息，最后一个 Caused by 是根因。异常消息可以有多行，
     * 例如 MyBatis 用 ### 开头的几行说明出错的语句与原因，这些行并入所在异常的消息。
     */
    private static ParsedStack parse(List<String> lines) {
        List<Block> blocks = new ArrayList<>();
        List<String> frames = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.strip();
            if (trimmed.startsWith("Caused by")) {
                Matcher cause = CAUSED_BY.matcher(trimmed);
                if (cause.find()) {
                    Block block = new Block(cause.group(1));
                    block.append(afterClass(trimmed, block.exception()));
                    blocks.add(block);
                }
                continue;
            }
            if (trimmed.startsWith("at ")) {
                Matcher frame = FRAME.matcher(trimmed);
                if (frame.matches()) {
                    frames.add(cutInner(frame.group(1)) + "." + cutInner(frame.group(2)));
                }
                continue;
            }
            if (trimmed.startsWith("...") || trimmed.startsWith("Suppressed:") || trimmed.isEmpty()) continue;
            if (blocks.isEmpty()) {
                // 第一条不是帧、不是 Caused by 的行就是抛异常的那一行
                Matcher head = EXCEPTION_LINE.matcher(trimmed);
                if (!head.find()) continue;
                Block block = new Block(head.group(1));
                block.append(afterClass(trimmed, block.exception()));
                blocks.add(block);
            } else {
                blocks.getLast().append(trimmed);
            }
        }
        Block top = blocks.isEmpty() ? null : blocks.getFirst();
        Block root = blocks.size() > 1 ? blocks.getLast() : null;
        return new ParsedStack(top == null ? null : top.exception(), root == null ? null : root.exception(),
                new Messages(top == null ? "" : top.message(), root == null ? "" : root.message()), frames);
    }

    /** 异常类名之后的消息；类名后面没有冒号时为空。 */
    private static String afterClass(String line, String exceptionClass) {
        int start = line.indexOf(exceptionClass);
        if (start < 0) return null;
        String rest = line.substring(start + exceptionClass.length());
        if (rest.startsWith(":")) rest = rest.substring(1);
        return rest.strip();
    }

    private static String cutInner(String name) {
        int split = name.indexOf('$');
        return split < 0 ? name : name.substring(0, split);
    }

    private record Messages(String top, String root) {
        /**
         * 用作模板的原文：顶层异常的消息；根因另有消息且顶层消息里没有包含它时，接在后面。
         * MyBatis 这类包装异常的顶层消息里已经写着根因，这时不重复接。
         */
        String forTemplate() {
            String cause = root.strip();
            String head = abbreviate(top.strip(), cause.isEmpty() ? MAX_RAW_MESSAGE : MAX_RAW_MESSAGE - MAX_RAW_CAUSE_MESSAGE - CAUSE_JOIN.length());
            if (cause.isEmpty() || head.contains(cause)) return head;
            if (head.isEmpty()) return abbreviate(cause, MAX_RAW_CAUSE_MESSAGE);
            return head + CAUSE_JOIN + abbreviate(cause, MAX_RAW_CAUSE_MESSAGE);
        }
    }

    private static final class Block {
        private final String exception;
        private final StringBuilder message = new StringBuilder();

        Block(String exception) {
            this.exception = exception;
        }

        String exception() {
            return exception;
        }

        void append(String line) {
            if (line == null || line.isEmpty()) return;
            if (!message.isEmpty()) message.append('\n');
            message.append(line);
        }

        String message() {
            return message.toString();
        }
    }

    private record ParsedStack(String topException, String rootException, Messages messages, List<String> frames) {
        String firstAppFrame(List<String> appPackages, boolean excludeFrameworks) {
            for (String frame : frames) {
                if (isApplicationFrame(frame, appPackages, excludeFrameworks)) return frame;
            }
            return null;
        }
    }

    private static boolean isApplicationFrame(String frame, List<String> appPackages, boolean excludeFrameworks) {
        int split = frame.lastIndexOf('.');
        String owner = split > 0 ? frame.substring(0, split) : frame;
        if (excludeFrameworks) {
            return FRAMEWORK_PACKAGES.stream().noneMatch(owner::startsWith);
        }
        return appPackages.stream().anyMatch(owner::startsWith);
    }

    private static List<MergeRule> rulesFor(List<MergeRule> rules, String logger, String exception) {
        List<MergeRule> matched = new ArrayList<>();
        for (MergeRule rule : rules == null ? List.<MergeRule>of() : rules) {
            if ("LOGGER".equals(rule.matchType()) && rule.matchValue() != null && rule.matchValue().equals(logger == null ? null : logger.strip())) {
                matched.add(rule);
            } else if ("EXCEPTION".equals(rule.matchType()) && rule.matchValue() != null
                    && (rule.matchValue().equals(exception) || (exception != null && exception.endsWith("." + rule.matchValue())))) {
                matched.add(rule);
            }
        }
        return matched;
    }

    /** 特例直接指定的模板；没有特例或特例只追加了替换时返回 null。 */
    private static String fixedTemplate(List<MergeRule> rules) {
        for (MergeRule rule : rules) {
            if (rule.fixedTemplate() != null && !rule.fixedTemplate().isBlank()) {
                return abbreviate(rule.fixedTemplate().strip(), MAX_TEMPLATE_LENGTH);
            }
        }
        return null;
    }

    /** 供模板使用的原文：有堆栈时取异常自带的消息，没有再取 message 列。 */
    private static String rawMessage(Messages messages, String fallback) {
        String raw = messages.forTemplate();
        if (!raw.isEmpty()) return raw;
        return fallback == null ? "" : fallback.strip();
    }

    /** 不带归并特例的消息模板，供日志聚类视图按同一口径归并（REQ-a365eca5）；空消息返回空串。 */
    public static String messageTemplateOf(String rawMessage) {
        return messageTemplate(rawMessage, List.of());
    }

    /** 消息模板：先执行特例追加的替换（它看到的是原文），再保护带含义的编码，依次替换网址与路径、标识、时间、数字、长单号、过长的引号内容。 */
    static String messageTemplate(String raw, List<MergeRule> mergeRules) {
        if (raw == null || raw.isBlank()) return "";
        String text = WHITESPACE.matcher(raw.strip()).replaceAll(" ");
        for (MergeRule rule : mergeRules == null ? List.<MergeRule>of() : mergeRules) {
            if (rule.extraReplacements() == null) continue;
            for (String[] replacement : rule.extraReplacements()) {
                if (replacement == null || replacement.length < 2 || replacement[0] == null || replacement[0].isBlank()) continue;
                try {
                    text = Pattern.compile(replacement[0]).matcher(text)
                            .replaceAll(Matcher.quoteReplacement(replacement[1] == null ? "" : replacement[1]));
                } catch (RuntimeException ignored) {
                    // 特例里的正则写错了：跳过这一条，不让一行信号拖垮整轮归并
                }
            }
        }
        Map<String, String> kept = new LinkedHashMap<>();
        Matcher codes = CODE_LIKE.matcher(text);
        StringBuilder protectedText = new StringBuilder();
        int cursor = 0;
        while (codes.find()) {
            // 编码里只有字母没有数字的不怕被数字规则误伤，不用保护
            if (!codes.group().matches(".*\\d.*")) continue;
            // 占位符只用控制字符：不能带数字或字母，否则会被后面的替换规则改坏
            String token = "\u0002" + "\u0004".repeat(kept.size() + 1) + "\u0003";
            kept.put(token, codes.group());
            protectedText.append(text, cursor, codes.start()).append(token);
            cursor = codes.end();
        }
        protectedText.append(text.substring(cursor));
        String work = protectedText.toString();

        work = URL.matcher(work).replaceAll("<URL>");
        work = PATH.matcher(work).replaceAll("<PATH>");
        work = UUID.matcher(work).replaceAll("<ID>");
        work = HEX_PREFIXED.matcher(work).replaceAll("<ID>");
        work = HEX_WITH_DIGIT.matcher(work).replaceAll("<ID>");
        work = HEX_LONG.matcher(work).replaceAll("<ID>");
        work = EMAIL.matcher(work).replaceAll("<ID>");
        work = IPV4.matcher(work).replaceAll("<ID>");
        work = DATE_TIME.matcher(work).replaceAll("<TIME>");
        work = LONG_ALNUM.matcher(work).replaceAll("<NO>");
        work = NUMBER.matcher(work).replaceAll("<N>");
        work = LONG_QUOTED.matcher(work).replaceAll("<STR>");

        for (Map.Entry<String, String> entry : kept.entrySet()) {
            work = work.replace(entry.getKey(), entry.getValue());
        }
        return abbreviate(WHITESPACE.matcher(work).replaceAll(" ").strip(), MAX_TEMPLATE_LENGTH);
    }

    private static String firstNonBlank(String preferred, String fallback) {
        return preferred != null && !preferred.isBlank() ? preferred.strip() : fallback;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String abbreviate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
