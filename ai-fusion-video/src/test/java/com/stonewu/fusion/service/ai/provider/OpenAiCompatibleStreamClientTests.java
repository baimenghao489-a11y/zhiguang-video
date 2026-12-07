package com.stonewu.fusion.service.ai.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stonewu.fusion.common.BusinessException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 原生流式客户端的行为单测。
 * <p>
 * 用 JDK 自带的 HttpServer 起一个本地假服务端，把「SSE 怎么被拆成正文与思考」「错误怎么被翻译」
 * 这类最容易出错的解析逻辑钉死，不依赖外网与真实凭证。
 * <p>
 * 流式片段一律用 Jackson 生成而不是手写转义：反推的正文本身就是 JSON，
 * 手写双层转义极易写出「看着对其实不合法」的样本，测试反而失真。
 */
class OpenAiCompatibleStreamClientTests {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final OpenAiCompatibleStreamClient client = new OpenAiCompatibleStreamClient();
    private HttpServer server;
    private final AtomicReference<Handler> handler = new AtomicReference<>();

    /** 假服务端的响应策略。 */
    private interface Handler {
        void handle(com.sun.net.httpserver.HttpExchange exchange) throws IOException;
    }

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v3/chat/completions", exchange -> {
            try {
                handler.get().handle(exchange);
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private OpenAiCompatibleStreamClient.Endpoint endpoint() {
        return new OpenAiCompatibleStreamClient.Endpoint(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v3/chat/completions",
                "test-key", null);
    }

    private ObjectNode body() {
        ObjectNode body = JSON.createObjectNode();
        body.put("model", "test-model");
        return body;
    }

    /** 构造一个标准的流式片段。 */
    private String chunk(String content, String reasoning, String finishReason) {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode choice = root.putArray("choices").addObject();
        choice.put("index", 0);
        ObjectNode delta = choice.putObject("delta");
        if (reasoning != null) {
            delta.put("reasoning_content", reasoning);
        }
        if (content != null) {
            delta.put("content", content);
        }
        if (finishReason != null) {
            choice.put("finish_reason", finishReason);
        }
        return root.toString();
    }

    /** 构造用量片段（方舟在末尾单独发一条 choices 为空的 usage）。 */
    private String usageChunk(long completion, long reasoning) {
        ObjectNode root = JSON.createObjectNode();
        root.putArray("choices");
        ObjectNode usage = root.putObject("usage");
        usage.put("completion_tokens", completion);
        usage.putObject("completion_tokens_details").put("reasoning_tokens", reasoning);
        return root.toString();
    }

    /** 按 SSE 协议写出若干片段，最后补 [DONE]。 */
    private Handler sseHandler(int status, String... chunks) {
        return exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(status, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (String chunk : chunks) {
                    out.write(("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        };
    }

    @Test
    @DisplayName("正文与推理分别回调，finish_reason 与 usage 被正确捕获")
    void streamsTextAndReasoning() {
        String payload = "{\"shots\":[]}";
        handler.set(sseHandler(200,
                chunk(null, "先看", null),
                chunk(null, "画面", null),
                chunk(payload, null, null),
                chunk("", null, "stop"),
                usageChunk(120, 90)));

        List<String> text = new ArrayList<>();
        List<String> thinking = new ArrayList<>();
        OpenAiCompatibleStreamClient.StreamOutcome outcome = client.streamChat(
                endpoint(), body(), TIMEOUT, text::add, thinking::add);

        assertThat(String.join("", text)).isEqualTo(payload);
        assertThat(String.join("", thinking)).isEqualTo("先看画面");
        assertThat(outcome.finishReason()).isEqualTo("stop");
        assertThat(outcome.completionTokens()).isEqualTo(120);
        assertThat(outcome.reasoningTokens()).isEqualTo(90);
    }

    @Test
    @DisplayName("finish_reason=length 会被上报，供上层判定截断")
    void reportsLengthFinishReason() {
        String truncated = "{\"shots\":[{";
        handler.set(sseHandler(200,
                chunk(truncated, null, null),
                chunk("", null, "length")));

        StringBuilder text = new StringBuilder();
        OpenAiCompatibleStreamClient.StreamOutcome outcome = client.streamChat(
                endpoint(), body(), TIMEOUT, text::append, null);

        assertThat(outcome.finishReason()).isEqualTo("length");
        assertThat(text).hasToString(truncated);
    }

    @Test
    @DisplayName("HTTP 错误：把服务端的 message 带进异常，而不是只报状态码")
    void translatesHttpError() {
        handler.set(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            byte[] error = ("{\"error\":{\"code\":\"ModelNotOpen\","
                    + "\"message\":\"Your account has not activated the model\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, error.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(error);
            }
        });

        assertThatThrownBy(() -> client.streamChat(endpoint(), body(), TIMEOUT, null, null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("404")
                .hasMessageContaining("has not activated the model");
    }

    @Test
    @DisplayName("流内 error 对象：立刻抛出，不静默当成空输出")
    void translatesInStreamError() {
        handler.set(sseHandler(200,
                "{\"error\":{\"message\":\"context length exceeded\",\"code\":\"InvalidParameter\"}}"
        ));

        assertThatThrownBy(() -> client.streamChat(endpoint(), body(), TIMEOUT, null, null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("context length exceeded");
    }

    @Test
    @DisplayName("请求体未声明 stream 时按流式补齐，避免把整段 JSON 当 SSE 读")
    void forcesStreamFlag() {
        AtomicReference<String> received = new AtomicReference<>();
        handler.set(exchange -> {
            received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
        });

        client.streamChat(endpoint(), body(), TIMEOUT, null, null);

        assertThat(received.get()).contains("\"stream\":true");
    }
}
