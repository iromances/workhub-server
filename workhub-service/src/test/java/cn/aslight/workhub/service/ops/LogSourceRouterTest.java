package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.model.ops.SystemAlertLogSourceType;
import cn.aslight.workhub.model.ops.SystemAlertScopeEntity;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 来源路由（REQ-ac608c0d）：按范围自己的来源类型给实现，装重了启动就失败，没装就明确报错、不回退到 ELK。 */
class LogSourceRouterTest {

    private final SystemAlertLogSource elk = source("ELK");
    private final SystemAlertLogSource lts = source("LTS");

    @Test
    void routesByTheScopesOwnSourceTypeAndDefaultsToElk() {
        var router = new LogSourceRouter(List.of(elk, lts));

        assertSame(elk, router.source(SystemAlertLogSourceType.ELK));
        assertSame(lts, router.source(SystemAlertLogSourceType.LTS));
        // 不传、传空白都按 ELK；大小写和首尾空白不敏感。
        assertSame(elk, router.source(scope(null)));
        assertSame(elk, router.source(scope("  ")));
        assertSame(lts, router.source(scope("LTS")));
        assertSame(lts, router.source(scope("lts")));
        assertEquals("不支持的日志来源：KIBANA",
                assertThrows(IllegalArgumentException.class, () -> router.source(scope("KIBANA"))).getMessage());
    }

    @Test
    void missingImplementationIsAnExplicitErrorNotAFallbackToElk() {
        var onlyElk = new LogSourceRouter(List.of(elk));

        assertEquals("日志来源未安装：LTS", assertThrows(IllegalStateException.class,
                () -> onlyElk.source(scope("LTS"))).getMessage());
        assertEquals("日志来源未安装：LTS", assertThrows(IllegalStateException.class,
                () -> onlyElk.source(SystemAlertLogSourceType.LTS)).getMessage());
    }

    @Test
    void duplicateOrMissingRegistrationFailsAtStartup() {
        var duplicate = assertThrows(IllegalStateException.class, () -> new LogSourceRouter(List.of(elk, source("ELK"))));
        assertEquals("日志来源重复登记：ELK", duplicate.getMessage());

        var untyped = source(null);
        var missing = assertThrows(IllegalStateException.class, () -> new LogSourceRouter(List.of(elk, untyped)));
        assertEquals("日志来源实现没有登记来源类型：" + untyped.getClass().getName(), missing.getMessage());

        var blank = assertThrows(IllegalStateException.class, () -> new LogSourceRouter(List.of(source(" "))));
        assertEquals("日志来源实现没有登记来源类型：", blank.getMessage().substring(0, "日志来源实现没有登记来源类型：".length()));
    }

    private static SystemAlertLogSource source(String type) {
        var source = mock(SystemAlertLogSource.class);
        when(source.sourceType()).thenReturn(type);
        return source;
    }

    private static SystemAlertScopeEntity scope(String sourceType) {
        var scope = new SystemAlertScopeEntity();
        scope.setSourceType(sourceType);
        return scope;
    }
}
