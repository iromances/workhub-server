package cn.aslight.workhub.service.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** 本机 ZCode 定位：环境变量优先，其次取登记的安装位置；找不到时说明如何显式配置。 */
class ZCodeLocatorTest {
    @TempDir Path directory;
    private final AtomicReference<String> override = new AtomicReference<>();
    private final AtomicReference<String> nodeOverride = new AtomicReference<>();
    private final AtomicReference<List<String>> installations = new AtomicReference<>(List.of());
    private final AtomicInteger queries = new AtomicInteger();

    private Path installation(String name) throws Exception {
        Path script = directory.resolve(name).resolve("resources/glm/zcode.cjs");
        Files.createDirectories(script.getParent());
        Files.writeString(script, "// fixture");
        return script;
    }

    private ZCodeLocator locator(boolean windows) {
        return new ZCodeLocator(windows, directory, override::get, nodeOverride::get, () -> { queries.incrementAndGet(); return installations.get(); });
    }

    @Test void runtimeFallsBackToTheLocalEnvironmentAndThenPathNodeOnlyWhenNotConfigured() {
        var locator = locator(true);
        assertEquals("/opt/node/bin/node", locator.node(" /opt/node/bin/node "));
        assertEquals("node", locator.node(null));
        assertEquals("node", locator.node(" "));
        nodeOverride.set(" D:\\nodejs\\node.exe ");
        assertEquals("D:\\nodejs\\node.exe", locator.node(null));
        assertEquals("/opt/node/bin/node", locator.node(" /opt/node/bin/node "));
    }

    @Test void windowsTakesTheFirstRegisteredInstallationThatContainsTheScript() throws Exception {
        Path script = installation("custom/zcode");
        installations.set(List.of(" ", directory.resolve("missing").toString(), directory.resolve("custom/zcode").toString()));
        assertEquals(script, locator(true).script());
    }

    @Test void windowsSkipsRegistrationsThatAreNotValidPaths() throws Exception {
        Path script = installation("custom/zcode");
        installations.set(List.of("\0not-a-path", directory.resolve("custom/zcode").toString()));
        assertEquals(script, locator(true).script());
    }

    @Test void windowsReportsNotFoundWhenNoRegistrationContainsTheScript() throws Exception {
        installations.set(List.of(directory.resolve("missing").toString()));
        assertEquals(ZCodeLocator.NOT_FOUND, assertThrows(IllegalArgumentException.class, () -> locator(true).script()).getMessage());
    }

    @Test void macLooksInSystemThenUserApplications() throws Exception {
        Path script = directory.resolve("Applications/ZCode.app/Contents/resources/glm/zcode.cjs");
        Files.createDirectories(script.getParent());
        Files.writeString(script, "// fixture");
        Path located = locator(false).script();
        // 开发机上可能真实安装在 /Applications，两种结果都说明按顺序查到了应用包。
        assertTrue(located.equals(script) || located.equals(Path.of("/Applications/ZCode.app/Contents/resources/glm/zcode.cjs")), located.toString());
        assertEquals(0, queries.get());
    }

    @Test void environmentOverrideWinsOverRegisteredLocationAndAcceptsDirectoryOrScript() throws Exception {
        Path script = installation("custom/zcode");
        installation("other/zcode");
        installations.set(List.of(directory.resolve("other/zcode").toString()));
        override.set(directory.resolve("custom/zcode").toString());
        assertEquals(script, locator(true).script());
        assertEquals(0, queries.get());
        override.set(script.toString());
        assertEquals(script, locator(true).script());
    }

    @Test void environmentOverrideMustBeAnExistingAbsoluteLocation() throws Exception {
        installation("custom/zcode");
        var locator = locator(true);
        override.set("custom/zcode");
        assertEquals("环境变量 " + ZCodeLocator.EXECUTABLE_ENVIRONMENT + " 须使用绝对路径", assertThrows(IllegalArgumentException.class, locator::script).getMessage());
        override.set(directory.resolve("missing").toString());
        assertTrue(assertThrows(IllegalArgumentException.class, locator::script).getMessage()
                .startsWith("环境变量 " + ZCodeLocator.EXECUTABLE_ENVIRONMENT + " 指向的 ZCode 不存在："));
        override.set("bad\npath");
        assertEquals("环境变量 " + ZCodeLocator.EXECUTABLE_ENVIRONMENT + " 路径无效", assertThrows(IllegalArgumentException.class, locator::script).getMessage());
    }

    @Test void locatedScriptIsReusedUntilItDisappears() throws Exception {
        Path script = installation("custom/zcode");
        installations.set(List.of(directory.resolve("custom/zcode").toString()));
        var locator = locator(true);
        assertEquals(script, locator.script());
        assertEquals(script, locator.script());
        assertEquals(1, queries.get());
        Files.delete(script);
        assertEquals(ZCodeLocator.NOT_FOUND, assertThrows(IllegalArgumentException.class, locator::script).getMessage());
        assertEquals(2, queries.get());
    }
}
