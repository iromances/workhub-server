package cn.aslight.workhub.mcp.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** 仅公开构建时收录的仓库指引和研发规范。 */
public final class WorkhubGuides {
    private WorkhubGuides() {}

    public static String read(String path) {
        if (!(path.equals("AGENTS.md") || path.equals("docs/业务线/AGENTS.md")
                || path.matches("docs/研发规范/(?:[\\p{L}\\p{N}_-]+/)*[\\p{L}\\p{N}_-]+\\.md"))) {
            throw new IllegalArgumentException("规范路径无效");
        }
        try (var in = WorkhubGuides.class.getResourceAsStream("/workhub-guides/" + path)) {
            if (in == null) throw new IllegalArgumentException("应用内没有此规范：" + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取规范：" + path, ex);
        }
    }
}
