package cn.aslight.workhub.service.ops.signal;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 指纹计算（REQ-8537152e）：带堆栈、不带堆栈、嵌套根因、变量替换、保留清单，以及特例与降级。 */
class SignalFingerprintTest {
    private final SignalFingerprint fingerprint = new SignalFingerprint(List.of("cn.aslight"));

    private static final String STACK = """
            java.lang.RuntimeException: 订单 20261219000123 扣款失败，耗时 3205ms，请求 /api/pay/notify?orderNo=20261219000123
            \tat cn.aslight.workhub.service.payment.PayService.deduct(PayService.java:88)
            \tat cn.aslight.workhub.controller.PayController.notify(PayController.java:40)
            Caused by: java.lang.IllegalStateException: 余额不足 order=20261219000123 at 2026-12-19 10:03:22
            \tat cn.aslight.workhub.service.payment.BalanceService.check(BalanceService.java:61)
            \tat cn.aslight.workhub.service.payment.PayService.deduct(PayService.java:85)
            \t... 42 more
            """;

    private static SignalFingerprint.Input input(String stack, String message, String logger, String errorType) {
        return new SignalFingerprint.Input("scf-order", "PROD", errorType, stack, message, logger);
    }

    @Test
    void parsesTopAndRootExceptionAndFirstApplicationFrame() {
        var parts = fingerprint.parts(input(STACK, null, "cn.aslight.pay.PayService", null), null);

        assertEquals("java.lang.RuntimeException", parts.topException());
        assertEquals("java.lang.IllegalStateException", parts.rootCause(), "最后一个 Caused by 是根因");
        assertEquals("cn.aslight.workhub.service.payment.PayService.deduct", parts.appFrame(), "只留类名.方法名，去掉行号与文件名");
        assertTrue(parts.fromStack());
        assertEquals("订单 <N> 扣款失败，耗时 <N>ms，请求 <PATH>?orderNo=<N> <= 余额不足 order=<N> at <TIME>", parts.messageTemplate(),
                "取异常自带的消息，不取 message 列；根因另有消息时接在后面");
        assertEquals(64, fingerprint.of(input(STACK, null, "cn.aslight.pay.PayService", null), null).length());
    }

    @Test
    void sameCodePathWithDifferentIdsAndLineNumbersGetsTheSameFingerprint() {
        String other = STACK.replace("20261219000123", "20261220000456")
                .replace("3205ms", "4180ms")
                .replace("(PayService.java:88)", "(PayService.java:90)")
                .replace("2026-12-19 10:03:22", "2026-12-20 11:04:23");

        assertEquals(fingerprint.of(input(STACK, null, "pay", null), null), fingerprint.of(input(other, null, "pay", null), null),
                "变量、行号、时间都不影响指纹");
        assertNotEquals(fingerprint.of(input(STACK, null, "pay", null), null),
                fingerprint.of(input(STACK.replace("java.lang.IllegalStateException", "java.lang.IllegalArgumentException"), null, "pay", null), null),
                "根因不同，指纹不同");
        assertNotEquals(fingerprint.of(input(STACK, null, "pay", null), null),
                fingerprint.of(input(STACK.replace("PayService.deduct", "PayService.refund"), null, "pay", null), null),
                "抛出位置不同，指纹不同");
        assertNotEquals(fingerprint.of(input(STACK, null, "pay", null), null),
                fingerprint.of(new SignalFingerprint.Input("scf-order", "TEST", null, STACK, null, "pay"), null),
                "环境不同，指纹不同");
    }

    @Test
    void withoutStackTheLoggerTakesThePlaceOfExceptionAndFrame() {
        var first = fingerprint.parts(input(null, "订单 20261219000123 扣款失败，耗时 3205ms", "cn.aslight.pay.PayService", null), null);
        var second = fingerprint.parts(input(null, "订单 20261220000456 扣款失败，耗时 4180ms", "cn.aslight.pay.PayService", null), null);

        assertFalse(first.fromStack());
        assertNull(first.topException());
        assertEquals("订单 <N> 扣款失败，耗时 <N>ms", first.messageTemplate(), "没有异常自带的消息时取 message 列");
        assertEquals(fingerprint.of(input(null, "订单 20261219000123 扣款失败，耗时 3205ms", "cn.aslight.pay.PayService", null), null),
                fingerprint.of(input(null, "订单 20261220000456 扣款失败，耗时 4180ms", "cn.aslight.pay.PayService", null), null));
        assertNotEquals(fingerprint.of(input(null, "扣款失败 1", "cn.aslight.pay.PayService", null), null),
                fingerprint.of(input(null, "扣款失败 2", "cn.aslight.pay.RefundService", null), null), "纯文本错误靠 logger 区分出处");
    }

    @Test
    void errorTypeWinsOverTheParsedTopException() {
        var parts = fingerprint.parts(input("java.lang.RuntimeException: 超时", null, "pay", "java.net.SocketTimeoutException"), null);

        assertEquals("java.net.SocketTimeoutException", parts.topException());
        assertEquals("java.net.SocketTimeoutException", parts.rootCause(), "没有 Caused by 时根因就是顶层异常");
    }

    @Test
    void variablesBecomePlaceholdersInOrder() {
        String raw = "用户 550e8400-e29b-41d4-a716-446655440000 在 2026-12-19 10:03:22 从 10.20.30.40 访问 https://example.com/a/b?id=99 失败，" +
                "邮箱 a.b@example.com，单号 20261219000123XYZ，trace=0x7f3a9c11，占比 12.5%，备注=\"这是一段为了演示替换规则而故意写得超过二十四个字符的引号内容\"";
        String template = SignalFingerprint.messageTemplate(raw, null);

        assertEquals("用户 <ID> 在 <TIME> 从 <ID> 访问 <URL> 失败，邮箱 <ID>，单号 <NO>，trace=<ID>，占比 <N>%，备注=<STR>", template);
        assertEquals("耗时 <N>ms", SignalFingerprint.messageTemplate("耗时 3205ms", null));
        assertEquals("耗时 <N>ms", SignalFingerprint.messageTemplate("耗时 41ms", null));
        assertEquals("", SignalFingerprint.messageTemplate(null, null));
        assertEquals("a b", SignalFingerprint.messageTemplate("a   b", null), "连续空白压成一个空格");
    }

    @Test
    void meaningfulShortCodesAndThreadNamesAreHandled() {
        assertEquals("业务错误码 ERR_1001 金额 <N>", SignalFingerprint.messageTemplate("业务错误码 ERR_1001 金额 100", null), "带数字的编码保留");
        assertEquals("业务错误码 ERR_1001 金额 <N>", SignalFingerprint.messageTemplate("业务错误码 ERR_1001 金额 200", null));
        assertEquals("余额不足 ACCT_BALANCE_NOT_ENOUGH", SignalFingerprint.messageTemplate("余额不足 ACCT_BALANCE_NOT_ENOUGH", null));
        assertEquals("线程 http-nio-<N>-exec-<N> 超时", SignalFingerprint.messageTemplate("线程 http-nio-8080-exec-3 超时", null),
                "线程名里的编号是变量，不整段保护");
        assertEquals("版本 v<N>.<N>", SignalFingerprint.messageTemplate("版本 v1.2.3", null), "小数连同后面一位一起算一个数");
        assertEquals("路径 <PATH> 不存在", SignalFingerprint.messageTemplate("路径 /Users/aslight/data/app.log 不存在", null));
        assertEquals("路径 <PATH> 不存在", SignalFingerprint.messageTemplate("路径 C:\\Users\\aslight\\app.log 不存在", null));
    }

    @Test
    void firstApplicationFrameSkipsFrameworkFrames() {
        String frameworkFirst = """
                java.lang.NullException
                \tat org.springframework.web.servlet.DispatcherServlet.doDispatch(DispatcherServlet.java:1104)
                \tat jakarta.servlet.http.HttpServlet.service(HttpServlet.java:631)
                \tat cn.aslight.workhub.web.AController.handle(AController.java:30)
                """;
        var parts = fingerprint.parts(input(frameworkFirst, null, "web", null), null);

        assertEquals("cn.aslight.workhub.web.AController.handle", parts.appFrame());

        // 整个堆栈里没有本方代码：应用帧为空，不拿框架帧凑数
        String frameworkOnly = """
                java.lang.NullException
                \tat org.springframework.web.servlet.DispatcherServlet.doDispatch(DispatcherServlet.java:1104)
                """;
        assertNull(fingerprint.parts(input(frameworkOnly, null, "web", null), null).appFrame());
    }

    @Test
    void mergeRulesAddReplacementsOrAFixedTemplate() {
        String message = "租户 t_1001 的配额已用完，剩余 5 次，于 2026-12-19";
        var extra = List.of(new SignalFingerprint.MergeRule("LOGGER", "cn.aslight.quota.QuotaService",
                List.<String[]>of(new String[]{"租户 \\w+ 的", "租户 <TENANT> 的"}), null));
        var fixed = List.of(new SignalFingerprint.MergeRule("EXCEPTION", "QuotaExceededException", null, "配额耗尽"));
        var unrelated = List.of(new SignalFingerprint.MergeRule("LOGGER", "cn.aslight.other.Other", List.<String[]>of(new String[]{"5", "五"}), null));
        var broken = List.of(new SignalFingerprint.MergeRule("LOGGER", "cn.aslight.quota.QuotaService",
                List.<String[]>of(new String[]{"([unclosed", "x"}, new String[]{"剩余", "还剩"}), null));

        assertEquals("租户 <TENANT> 的配额已用完，剩余 <N> 次，于 <TIME>",
                fingerprint.parts(input("cn.aslight.quota.QuotaExceededException: " + message, message, "cn.aslight.quota.QuotaService", null), extra).messageTemplate());
        assertEquals("配额耗尽",
                fingerprint.parts(input("cn.aslight.quota.QuotaExceededException: " + message, message, "q", null), fixed).messageTemplate(), "异常类按简单名也能匹配");
        assertEquals("租户 t_1001 的配额已用完，剩余 <N> 次，于 <TIME>",
                fingerprint.parts(input("cn.aslight.quota.QuotaExceededException: " + message, message, "cn.aslight.quota.QuotaService", null), unrelated).messageTemplate(),
                "与这条信号无关的特例不生效");
        assertEquals("租户 t_1001 的配额已用完，还剩 <N> 次，于 <TIME>",
                fingerprint.parts(input("cn.aslight.quota.QuotaExceededException: " + message, message, "cn.aslight.quota.QuotaService", null), broken).messageTemplate(),
                "写错的正则跳过，后面的照常生效");
    }

    @Test
    void degradedFingerprintIgnoresTheMessageTemplate() {
        var first = input("java.lang.IllegalStateException: 订单 1 失败\n\tat cn.aslight.pay.PayService.deduct(PayService.java:1)", null, "pay", null);
        var second = input("java.lang.IllegalStateException: 完全不同的另一句话 998\n\tat cn.aslight.pay.PayService.deduct(PayService.java:9)", null, "pay", null);

        assertNotEquals(fingerprint.of(first, null), fingerprint.of(second, null));
        assertEquals(fingerprint.degraded(first), fingerprint.degraded(second), "基数超限后只按异常与应用帧归并");
    }

    @Test
    void onlyTheFirstFortyLinesAreParsed() {
        StringBuilder late = new StringBuilder("java.lang.RuntimeException: 外层\n");
        for (int index = 0; index < 40; index++) {
            late.append("\tat cn.aslight.pay.Service.method").append(index).append("(Service.java:1)\n");
        }
        late.append("Caused by: java.lang.IllegalStateException: 真正的根因");

        var parts = fingerprint.parts(input(late.toString(), null, "pay", null), null);

        assertEquals("java.lang.RuntimeException", parts.rootCause(), "第 41 行之后不再解析");
        assertEquals("cn.aslight.pay.Service.method0", parts.appFrame());
    }

    @Test
    void emptyAndBlankStacksAreTreatedAsNoStack() {
        assertFalse(fingerprint.parts(input("", "x 1", "log", null), null).fromStack());
        assertFalse(fingerprint.parts(input("   \n  ", "x 1", "log", null), null).fromStack());
    }

    @Test
    void wovenSuffixesAndInnerClassNumbersDoNotSplitOneCodePath() {
        String first = """
                com.thchengtay.payment.common.exception.BizException: 【2】商户上送订单信息有误
                 at com.thchengtay.payment.business.channel.impl.AbstractPayChannelStrategyBiz.assemblePayInfoOrSmsNeedResponse(AbstractPayChannelStrategyBiz.java:528)
                 at com.thchengtay.payment.controller.OrderBusinessController.payment$original$O5xXtOit(OrderBusinessController.java:165)
                """;
        String second = first.replace("$original$O5xXtOit", "$original$wbnT17b0")
                .replace("(AbstractPayChannelStrategyBiz.java:528)", "(AbstractPayChannelStrategyBiz.java:531)");

        var heuristic = new SignalFingerprint(List.of());
        var parts = heuristic.parts(input(first, "【2】商户上送订单信息有误，未查询到该小额免密协议", "handler", null), null);
        assertEquals("com.thchengtay.payment.business.channel.impl.AbstractPayChannelStrategyBiz.assemblePayInfoOrSmsNeedResponse", parts.appFrame());
        assertEquals(heuristic.of(input(first, null, "handler", null), null), heuristic.of(input(second, null, "handler", null), null),
                "探针织入的后缀与行号变化不影响指纹");

        var lambda = heuristic.parts(input("""
                java.lang.RuntimeException: x
                \tat cn.aslight.pay.Service$$Lambda$123/0x0000000801a2b3c4.accept(Unknown Source)
                \tat cn.aslight.pay.Service$2.run(Service.java:10)
                """, null, "s", null), null);
        assertEquals("cn.aslight.pay.Service.accept", lambda.appFrame(), "Lambda 编号与匿名类编号不进指纹");
        var prefixed = heuristic.parts(input("java.lang.RuntimeException: x\n\tat app//cn.aslight.pay.Service.run(Service.java:1)", null, "s", null), null);
        assertEquals("cn.aslight.pay.Service.run", prefixed.appFrame());
    }

    @Test
    void multiLineMessagesAreKeptAndAWrappedCauseIsNotRepeated() {
        String mybatis = """
                org.springframework.dao.DataIntegrityViolationException:
                ### Error updating database.  Cause: com.mysql.cj.jdbc.exceptions.MysqlDataTruncation: Data truncation: Data too long for column 'ch_serial_no' at row 1
                ### The error may exist in com/amp/payment/dao/ChannelResultLogMapper.java (best guess)
                ### The error may involve com.amp.payment.dao.ChannelResultLogMapper.insert-Inline
                ### SQL: INSERT INTO channel_result_log  ( serial_no, channel )  VALUES  ( ?, ? )
                ### Cause: com.mysql.cj.jdbc.exceptions.MysqlDataTruncation: Data truncation: Data too long for column 'ch_serial_no' at row 1
                \tat com.amp.payment.service.impl.ChannelResultLogServiceImpl.save(ChannelResultLogServiceImpl.java:88)
                Caused by: com.mysql.cj.jdbc.exceptions.MysqlDataTruncation: Data truncation: Data too long for column 'ch_serial_no' at row 1
                \tat com.mysql.cj.cj.jdbc.ClientPreparedStatement.executeInternal(ClientPreparedStatement.java:963)
                """;
        var parts = new SignalFingerprint(List.of()).parts(input(mybatis, "渠道通知日志保存异常->:{}", "com.amp.payment.service.impl.ChannelResultLogServiceImpl", null), null);

        assertEquals("org.springframework.dao.DataIntegrityViolationException", parts.topException());
        assertEquals("com.mysql.cj.jdbc.exceptions.MysqlDataTruncation", parts.rootCause());
        assertEquals("com.amp.payment.service.impl.ChannelResultLogServiceImpl.save", parts.appFrame());
        String template = parts.messageTemplate();
        assertTrue(template.startsWith("### Error updating database. Cause: com.mysql.cj.jdbc.exceptions.MysqlDataTruncation: Data truncation: Data too long"
                + " for column 'ch_serial_no' at row <N> ### The error may exist in <PATH> (best guess)"
                + " ### The error may involve com.amp.payment.dao.ChannelResultLogMapper.insert-Inline ### SQL: INSERT INTO channel_result_log"),
                "多行消息并入模板，变量换成占位符：" + template);
        assertEquals(491, template.length(), "五个分段都在，没有到截断上限");
        assertEquals(2, count(template, "Data too long"), "顶层消息自身写了两处（Cause 与 ### Cause）；Caused by 的同一段不再第三次接上");
    }

    @Test
    void aCauseMessageMissingFromTheTopMessageIsAppended() {
        var wrapped = fingerprint.parts(input("""
                java.lang.IllegalStateException: 调用下游服务失败，订单号 20261219000123
                \tat cn.aslight.pay.PayService.deduct(PayService.java:88)
                Caused by: java.net.SocketTimeoutException: Read timed out
                \tat cn.aslight.pay.PayService.deduct(PayService.java:85)
                """, "调用下游服务失败", "cn.aslight.pay.PayService", null), null);

        assertEquals("调用下游服务失败，订单号 <N> <= Read timed out", wrapped.messageTemplate(), "根因的消息在顶层消息里没有，接在后面");
        assertEquals("java.net.SocketTimeoutException", wrapped.rootCause());

        var same = fingerprint.parts(input("""
                java.lang.IllegalStateException: Read timed out
                Caused by: java.net.SocketTimeoutException: Read timed out
                \tat cn.aslight.pay.PayService.deduct(PayService.java:85)
                """, null, "cn.aslight.pay.PayService", null), null);
        assertEquals("Read timed out", same.messageTemplate(), "顶层消息已经包含根因消息时不重复");
    }

    @Test
    void withoutAppPackagesTheFirstNonFrameworkFrameIsUsed() {
        var heuristic = new SignalFingerprint(List.of());
        String stack = """
                java.lang.IllegalStateException: bad
                \tat org.springframework.web.servlet.FrameworkServlet.doService(FrameworkServlet.java:1015)
                \tat jakarta.servlet.http.HttpServlet.service(HttpServlet.java:631)
                \tat com.thchengtay.payment.controller.OrderBusinessController.payment(OrderBusinessController.java:165)
                \tat com.thchengtay.payment.business.newpay.impl.OrderPayBizServiceImpl.executePay(OrderPayBizServiceImpl.java:133)
                """;

        assertEquals("com.thchengtay.payment.controller.OrderBusinessController.payment", heuristic.parts(input(stack, null, "handler", null), null).appFrame());
        assertNull(new SignalFingerprint(List.of("com.other")).parts(input(stack, null, "handler", null), null).appFrame(), "配置的包名对不上时不拿别的帧凑数");
        assertNull(heuristic.parts(input("""
                java.lang.IllegalStateException: bad
                \tat org.springframework.web.servlet.FrameworkServlet.doService(FrameworkServlet.java:1015)
                \tat org.apache.catalina.core.ApplicationFilterChain.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:123)
                """, null, "handler", null), null).appFrame(), "全是框架帧时应用帧为空");
    }

    @Test
    void subjectSplitsOneServiceAndExceptionByTask() {
        var first = new SignalFingerprint.Input("scf-pay", "PROD", null, STACK, null, "job#23 日终对账", "job#23 日终对账");
        var same = new SignalFingerprint.Input("scf-pay", "PROD", null, STACK, null, "job#23 日终对账", "job#23 日终对账");
        var otherTask = new SignalFingerprint.Input("scf-pay", "PROD", null, STACK, null, "job#41 优惠券同步", "job#41 优惠券同步");
        var otherException = new SignalFingerprint.Input("scf-pay", "PROD", null,
                STACK.replace("java.lang.IllegalStateException", "java.lang.IllegalArgumentException"), null, "job#23 日终对账", "job#23 日终对账");

        assertEquals(fingerprint.of(first, null), fingerprint.of(same, null), "同一任务同一异常，指纹相同");
        assertNotEquals(fingerprint.of(first, null), fingerprint.of(otherTask, null), "不同任务，指纹不同");
        assertNotEquals(fingerprint.of(first, null), fingerprint.of(otherException, null), "同一任务不同异常，指纹不同");
        assertEquals("job#23 日终对账", fingerprint.parts(first, null).subject());
        assertNotEquals(fingerprint.degraded(first), fingerprint.degraded(otherTask), "降级指纹同样按任务分开");
    }

    @Test
    void blankSubjectCountsAsNoSubject() {
        var without = input(STACK, null, "pay", null);
        assertEquals(fingerprint.of(without, null),
                fingerprint.of(new SignalFingerprint.Input("scf-order", "PROD", null, STACK, null, "pay", "   "), null), "空白任务按没有处理");
        assertNull(fingerprint.parts(without, null).subject(), "既有来源没有任务成分");
    }

    private static int count(String text, String part) {
        int found = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) found++;
        return found;
    }
}
