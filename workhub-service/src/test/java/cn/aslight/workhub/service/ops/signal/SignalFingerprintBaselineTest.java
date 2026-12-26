package cn.aslight.workhub.service.ops.signal;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.StringJoiner;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * REQ-c7c6b289 的指纹基线（Design 3.3）：这些数值在给指纹加“任务”成分之前，用当时的代码算出并固定在这里。
 * 任务成分只对任务失败来源生效，其余来源的指纹必须逐位不变。样例都用六参构造，任务成分为空。
 * 改了指纹的拼接或解析时这个测试会失败：那说明既有事件与字典条目的指纹会对不上，要先停下来评估。
 */
class SignalFingerprintBaselineTest {
    private static final String STACK = """
            java.lang.RuntimeException: 订单 20261219000123 扣款失败，耗时 3205ms，请求 /api/pay/notify?orderNo=20261219000123
            \tat cn.aslight.workhub.service.payment.PayService.deduct(PayService.java:88)
            \tat cn.aslight.workhub.controller.PayController.notify(PayController.java:40)
            Caused by: java.lang.IllegalStateException: 余额不足 order=20261219000123 at 2026-12-19 10:03:22
            \tat cn.aslight.workhub.service.payment.BalanceService.check(BalanceService.java:61)
            \tat cn.aslight.workhub.service.payment.PayService.deduct(PayService.java:85)
            \t... 42 more
            """;
    private static final String STACK_WITHOUT_CAUSE = "java.lang.NullPointerException: Cannot invoke \"String.length()\" because \"order\" is null\n"
            + "\tat cn.aslight.workhub.service.payment.PayService.deduct(PayService.java:88)";
    private static final String LOGGER = "cn.aslight.pay.PayService";

    /** 2026-12-26 在 main@2a50ec24（加任务成分之前）用现有代码算出。 */
    private static final String BASELINE = """
            STACK_WITH_CAUSE=554005629ec6f1d8662e45a63e7c5ea656137eaee1b2b1c41d6afac3033bcd61
            STACK_WITHOUT_CAUSE=236448ac0403f8c4d7af28fdd5c53732c35b879a47d1429819b2456acdc06f29
            TEXT_WITHOUT_STACK=9fb20695adf6ce5fdc131022aa01aafaa0cb3940a2b05c835cb27f126874933e
            TEXT_WITH_ERROR_TYPE=29d0ffefa8c9418258dc81f05f9e62fe19a80fcc1847137765784b4440263804
            ERROR_TYPE_WINS_OVER_STACK=597ef80de8efc9e872d538917941465494bb864ae738be3442fd8d327fb7bc7b
            DEGRADED=bc99ab97c4f60b349c7bccf78d509b2700093649cf036928f88053c8d19523e2
            WITHOUT_APP_PACKAGES=554005629ec6f1d8662e45a63e7c5ea656137eaee1b2b1c41d6afac3033bcd61
            """;

    @Test
    void fingerprintsOfExistingSourcesStayBitForBit() {
        SignalFingerprint fingerprint = new SignalFingerprint(List.of("cn.aslight"));
        StringJoiner actual = new StringJoiner("\n");
        actual.add("STACK_WITH_CAUSE=" + fingerprint.of(input(STACK, null, LOGGER, null), null));
        actual.add("STACK_WITHOUT_CAUSE=" + fingerprint.of(input(STACK_WITHOUT_CAUSE, null, LOGGER, null), null));
        actual.add("TEXT_WITHOUT_STACK=" + fingerprint.of(input(null, "订单 20261219000123 扣款失败，耗时 3205ms", LOGGER, null), null));
        actual.add("TEXT_WITH_ERROR_TYPE=" + fingerprint.of(input(null, "调用下游超时 5003ms", LOGGER, "java.net.SocketTimeoutException"), null));
        actual.add("ERROR_TYPE_WINS_OVER_STACK=" + fingerprint.of(input("java.lang.RuntimeException: 超时", null, LOGGER, "java.net.SocketTimeoutException"), null));
        actual.add("DEGRADED=" + fingerprint.degraded(input(STACK, null, LOGGER, null)));
        actual.add("WITHOUT_APP_PACKAGES=" + new SignalFingerprint(List.of()).of(input(STACK, null, LOGGER, null), null));
        assertEquals(BASELINE.strip(), actual.toString());
    }

    private static SignalFingerprint.Input input(String stack, String message, String logger, String errorType) {
        return new SignalFingerprint.Input("scf-order", "PROD", errorType, stack, message, logger);
    }
}
