package cn.aslight.workhub.service.ai;

import tools.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** 只接收公开正文。按字节切行，避免 HTTP 分片截断 UTF-8。无完成标记时不能把半段答案当成成功。 */
final class AgentApiStream {
    private final ObjectMapper json;
    private final Consumer<String> sink;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final StringBuilder data = new StringBuilder();
    private final StringBuilder text = new StringBuilder();
    private boolean done;
    private long last;

    AgentApiStream(ObjectMapper json, Consumer<String> sink) {
        this.json = json;
        this.sink = sink;
    }

    void accept(ByteBuffer bytes) {
        while (bytes.hasRemaining()) {
            byte b = bytes.get();
            if (b == '\n') {
                String s = line.toString(StandardCharsets.UTF_8).stripTrailing();
                line.reset();
                if (s.isEmpty()) flush();
                else if (s.startsWith("data:")) data.append(s.substring(5).stripLeading()).append('\n');
            } else line.write(b);
            if (line.size() + data.length() > 8_000_000) throw new IllegalStateException("流式事件过大");
        }
    }

    private void flush() {
        if (data.isEmpty()) return;
        String frame = data.toString().strip();
        data.setLength(0);
        if ("[DONE]".equals(frame)) { done = true; return; }
        var node = json.readTree(frame);
        var type = node.path("type").asText("");
        if (node.hasNonNull("error") || "error".equals(type) || "response.failed".equals(type)
                || "response.incomplete".equals(type)) throw new IllegalStateException("模型未能完成本轮输出");
        if ("response.completed".equals(type)) {
            if (!"completed".equals(node.path("response").path("status").asText("completed")))
                throw new IllegalStateException("回复不完整");
            done = true;
            return;
        }
        var choice = node.path("choices").path(0);
        if (choice.path("index").asInt(0) != 0 || done) return;
        var piece = "response.output_text.delta".equals(type) ? node.path("delta") : choice.path("delta").path("content");
        if (piece.isString()) {
            text.append(piece.asText());
            if (text.length() > 2_000_000) throw new IllegalStateException("回复过长");
            long now = System.nanoTime();
            if (last == 0 || now-last >= 100_000_000L) {
                sink.accept(text.toString());
                last = now;
            }
        }
        if (choice.hasNonNull("finish_reason")) {
            if (!"stop".equals(choice.path("finish_reason").asText())) throw new IllegalStateException("回复被截断");
            done = true;
        }
    }

    String finish() {
        accept(ByteBuffer.wrap(new byte[]{'\n','\n'}));
        if (!done || text.toString().isBlank()) throw new IllegalStateException("未收到完整的流式回复");
        sink.accept(text.toString());
        return text.toString();
    }
}
