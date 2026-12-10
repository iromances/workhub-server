package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 真机验证跨平台接入：CLI 命令只填 zcode、模型只写模型名时，由本机定位已安装的 ZCode，
 * 并按本机个人配置补全供应商后发起真实调用。会访问本机 ZCode 配置的模型服务，
 * 仅显式给出模型名时运行，例如 {@code -DargLine="-Dworkhub.test.zcode.bareModel=glm-5.3"}；
 * 可选 {@code workhub.test.zcode.reasoning} 指定推理档位，{@code workhub.test.zcode.image=true} 时附带一张纯色图片验证读图。
 */
@EnabledIfSystemProperty(named = "workhub.test.zcode.bareModel", matches = "[^/\\s]+")
class ZCodeHostLocationRealModelTest {
    private static final String SCHEMA = """
            {"type":"object","properties":{"status":{"type":"string","enum":["OK"]},"color":{"type":["string","null"]}},
             "required":["status","color"],"additionalProperties":false}
            """;

    @TempDir Path directory;

    private AiProviderConfigEntity provider() {
        var provider = new AiProviderConfigEntity();
        provider.setChannelType("CLI"); provider.setCliType("ZCODE"); provider.setCliCommand("zcode");
        provider.setDefaultModel(System.getProperty("workhub.test.zcode.bareModel"));
        provider.setDefaultReasoningLevel(System.getProperty("workhub.test.zcode.reasoning", "low"));
        return provider;
    }

    @Test void locatedInstallationAnswersStructuredRequestForBareModel() throws Exception {
        var json = new ObjectMapper();
        var provider = provider();
        String located = ZCodeLocator.host().script().toString();
        boolean withImage = Boolean.getBoolean("workhub.test.zcode.image");
        Path image = withImage ? greenImage() : null;
        String prompt = withImage
                ? "看这张图片，它的主色是什么？只返回 JSON：{\"status\":\"OK\",\"color\":\"<英文颜色名>\"}。"
                : "这是不含业务数据的连接测试。严格只返回 JSON：{\"status\":\"OK\",\"color\":null}。";
        try {
            String output = new ZCodeCliClient(json).execute(provider, provider.getDefaultModel(), provider.getDefaultReasoningLevel(), prompt, 240,
                    withImage ? List.of(image.toString()) : List.of(), SCHEMA, null, null, List.of());
            var result = json.readTree(output);
            assertEquals("OK", result.path("status").asText(), output);
            if (withImage) assertEquals("green", result.path("color").asText().toLowerCase(Locale.ROOT), output);
            System.out.println("ZCode located on this machine: " + located + "; bare model " + provider.getDefaultModel()
                    + " reasoning " + provider.getDefaultReasoningLevel() + " image=" + withImage + " answered " + output);
        } finally {
            if (image != null) Files.deleteIfExists(image);
        }
    }

    @Test void chatTurnRunsOnTheLocatedInstallationForBareModel() throws Exception {
        var json = new ObjectMapper();
        var provider = provider();
        Path workspace = Files.createTempDirectory(directory, "chat");
        var events = new LinkedHashMap<String, String>();
        ChatConversation.Listener listener = new ChatConversation.Listener() {
            @Override public void delta(String text) { events.put("delta", text); }
            @Override public void activity(String kind, String label, String detail) { events.put("activity:" + kind, label); }
        };
        var launch = new ZCodeCliClient(json).prepareChat(provider, provider.getDefaultModel(), provider.getDefaultReasoningLevel(), workspace,
                Files.createDirectory(workspace.resolve("turn")), null, "这是不含业务数据的连接测试，请只回复：收到", null, null, listener);
        Process process = launch.builder().redirectError(directory.resolve("stderr.log").toFile()).start();
        var failure = new AtomicReference<Throwable>();
        var descendants = new LinkedHashMap<Long, ProcessHandle>();
        try {
            launch.conversation().start(process.getOutputStream());
            Thread reader = Thread.ofVirtual().start(() -> {
                try { ZCodeCliClient.readProtocol(process.getInputStream(), launch.conversation(), ignored -> { }); }
                catch (Throwable ex) { failure.set(ex); }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(240);
            while (process.isAlive() && failure.get() == null && System.nanoTime() < deadline) {
                process.descendants().forEach(child -> descendants.put(child.pid(), child));
                process.waitFor(100, TimeUnit.MILLISECONDS);
            }
            if (failure.get() != null) throw new AssertionError("chat protocol failed", failure.get());
            assertTrue(ZCodeCliClient.stopTree(process, descendants), "chat process not reclaimed");
            reader.join(1000);
            assertEquals(0, process.exitValue(), "chat process exit; stderr=" + Files.readString(directory.resolve("stderr.log")));
            String reply = ((ChatConversation) launch.conversation()).resultText();
            assertNotNull(reply);
            assertTrue(reply.contains("收到"), reply);
            System.out.println("ZCode chat on this machine: model " + provider.getDefaultModel() + " reasoning " + provider.getDefaultReasoningLevel()
                    + " replied " + reply);
        } finally {
            ZCodeCliClient.stopTree(process, descendants);
            ZCodeCliClient.delete(workspace);
        }
    }

    private Path greenImage() throws IOException {
        var image = new BufferedImage(96, 96, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(Color.GREEN);
        graphics.fillRect(0, 0, 96, 96);
        graphics.dispose();
        Path file = Files.createTempFile(directory, "green-", ".png");
        ImageIO.write(image, "png", file.toFile());
        return file;
    }
}
