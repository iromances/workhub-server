package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import static org.junit.jupiter.api.Assertions.*;

class AgentApiStreamTest {
    @Test void liveHttpEmitsFirstPieceBeforeServerCompletes() throws Exception {
        for (boolean responses : List.of(false, true)) {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var seen = new CountDownLatch(1);
            var json = new ObjectMapper();
            server.createContext("/", exchange -> {
                try (exchange) {
                    if (!json.readTree(exchange.getRequestBody()).path("stream").asBoolean()) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                    exchange.sendResponseHeaders(200, 0);
                    var stream = exchange.getResponseBody();
                    String first = responses ? "{\"type\":\"response.output_text.delta\",\"delta\":\"你\"}"
                            : "{\"choices\":[{\"delta\":{\"content\":\"你\"}}]}";
                    stream.write(("data: " + first + "\n\n").getBytes(StandardCharsets.UTF_8));
                    stream.flush();
                    try {
                        if (!seen.await(3, TimeUnit.SECONDS)) return;
                    } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                    String last = responses ? "{\"type\":\"response.completed\"}" : "[DONE]";
                    stream.write(("data: " + first.replace("你", "好") + "\n\ndata: " + last + "\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                }
            });
            server.start();
            try {
                var provider = new AiProviderConfigEntity();
                provider.setApiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
                var call = new AiApiInvocation("test", provider, "local", "local", null, null, 6, "问", List.of(), null);
                java.util.function.Consumer<String> sink = s -> { if ("你".equals(s)) seen.countDown(); };
                assertEquals("你好", responses ? new OpenAiResponsesClient(json).execute(call, sink)
                        : new OpenAiChatClient(json).execute(call, sink));
            } finally { server.stop(0); }
        }
    }

    @Test void fragmentedUtf8OnlyPublishesAnswer() {
        var output = new ArrayList<String>();
        var stream = new AgentApiStream(new ObjectMapper(),output::add);
        String frames = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"私有\",\"content\":\"你\"}}]}\r\n\r\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"好\"}}]}\n\ndata: [DONE]\n\n";
        for (byte b : frames.getBytes(StandardCharsets.UTF_8)) stream.accept(ByteBuffer.wrap(new byte[]{b}));
        assertEquals("你好",stream.finish());
        assertEquals("你",output.getFirst());
        assertFalse(output.toString().contains("私有"));
    }

    @Test void responsesRequireCompletion() {
        var stream = new AgentApiStream(new ObjectMapper(),s -> {});
        stream.accept(StandardCharsets.UTF_8.encode("data: {\"type\":\"response.output_text.delta\",\"delta\":\"正文\"}\n\n"));
        assertThrows(IllegalStateException.class,stream::finish);
        stream.accept(StandardCharsets.UTF_8.encode("data: {\"type\":\"response.completed\"}\n\n"));
        assertEquals("正文",stream.finish());
    }
}
