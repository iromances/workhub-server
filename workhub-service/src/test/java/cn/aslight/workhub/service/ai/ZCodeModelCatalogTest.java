package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.model.ai.ZCodeModelCatalogRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class ZCodeModelCatalogTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void resolveOwnedOrderFollowsBaseThenOrderedThenExtraWithoutDuplicates() {
        assertEquals(
                List.of("b1", "e1", "b2", "e2"),
                ZCodeModelCatalogParser.resolveOwnedOrder(
                        List.of("b1", "b2", "b1"),
                        List.of("e1", "b2", "e2"),
                        List.of("unknown", "e1", "b2", "e1")));
    }

    @Test
    void normalizeBaseUrlStripsTrailingSlashBeforeQueryAndRejectsNonHttp() {
        assertEquals("https://api.example.com/v1", ZCodeModelCatalogParser.normalizeBaseUrl("https://api.example.com/v1///"));
        assertEquals("https://api.example.com/v1?a=1#h", ZCodeModelCatalogParser.normalizeBaseUrl("https://api.example.com/v1/?a=1#h"));
        assertEquals("http://127.0.0.1:8080", ZCodeModelCatalogParser.normalizeBaseUrl("http://127.0.0.1:8080/"));
        assertNull(ZCodeModelCatalogParser.normalizeBaseUrl("ftp://api.example.com/v1"));
        assertNull(ZCodeModelCatalogParser.normalizeBaseUrl("not a url"));
    }

    @Test
    @EnabledIfSystemProperty(named = "workhub.test.zcode.catalog", matches = "true")
    void readsInstalledConfigWithoutSpawningCli() {
        var service = new ZCodeModelCatalogService(new ZCodeCliClient(json), json);
        var request = new ZCodeModelCatalogRequest(
                System.getProperty("workhub.test.zcode.command"),
                System.getProperty("workhub.test.zcode.runtime"),
                System.getProperty("workhub.test.zcode.builtin"),
                System.getProperty("workhub.test.zcode.personal"),
                true);
        long firstStart = System.nanoTime();
        var response = service.query(request);
        long firstMs = (System.nanoTime() - firstStart) / 1_000_000L;

        long secondStart = System.nanoTime();
        var second = service.query(request);
        long secondMs = (System.nanoTime() - secondStart) / 1_000_000L;

        assertFalse(response.cached());
        assertEquals(response.models(), second.models());
        assertFalse(response.models().isEmpty());
        assertTrue(response.models().stream().anyMatch(m -> m.model().toLowerCase(Locale.ROOT).endsWith("/glm-5.3")));
        assertTrue(response.models().stream().anyMatch(m -> m.model().toLowerCase(Locale.ROOT).endsWith("/glm-5.3-flash")));
        for (var model : response.models()) {
            assertFalse(model.supportedReasoningEfforts().isEmpty(), "推理档位不应为空: " + model.model());
            assertTrue(model.supportedReasoningEfforts().stream()
                    .anyMatch(e -> e.reasoningEffort().equals(model.defaultReasoningEffort())),
                    "默认推理档位须在支持列表中: " + model.model());
        }
        System.out.println("Direct ZCode catalog loaded " + response.models().size()
                + " models: first=" + firstMs + " ms (includes ZCodeLocator), second=" + secondMs + " ms: "
                + response.models());
        assertTrue(firstMs < 10_000, "首次定位+读取配置耗时异常: " + firstMs + " ms");
        assertTrue(secondMs < 500, "后续直读本地配置耗时异常: " + secondMs + " ms");
    }
}
