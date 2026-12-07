package com.stonewu.fusion.service.ai.agentscope.mcp;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 同步 HTTP POST 模式的 MCP 客户端传输。
 * <p>
 * 适用于只支持 stateless JSON-RPC over HTTP POST 的 MCP 服务端
 * （例如 ModelScope 托管的部分 MCP 服务）。
 * 每次 sendMessage 都发起一次独立的 HTTP POST 请求，响应在 response body 中同步返回。
 */
@Slf4j
public class SyncHttpClientTransport implements McpClientTransport {

    private final String url;
    private final Map<String, String> headers;
    private final Duration timeout;
    private final McpJsonMapper jsonMapper;
    private final HttpClient httpClient;

    private volatile Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler;
    private volatile Consumer<Throwable> exceptionHandler;

    public SyncHttpClientTransport(String url, Map<String, String> headers,
                                    Map<String, String> queryParams, Duration timeout) {
        this.url = appendQueryParams(url, queryParams);
        this.headers = headers != null ? new ConcurrentHashMap<>(headers) : new ConcurrentHashMap<>();
        this.timeout = timeout != null ? timeout : Duration.ofSeconds(60);
        this.jsonMapper = McpJsonMapper.getDefault();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .build();
    }

    private static String appendQueryParams(String url, Map<String, String> queryParams) {
        if (queryParams == null || queryParams.isEmpty()) {
            return url;
        }
        StringBuilder sb = new StringBuilder(url);
        String separator = url.contains("?") ? "&" : "?";
        for (Map.Entry<String, String> entry : queryParams.entrySet()) {
            try {
                String key = java.net.URLEncoder.encode(entry.getKey(), java.nio.charset.StandardCharsets.UTF_8);
                String value = java.net.URLEncoder.encode(entry.getValue(), java.nio.charset.StandardCharsets.UTF_8);
                sb.append(separator).append(key).append("=").append(value);
            } catch (Exception e) {
                sb.append(separator).append(entry.getKey()).append("=").append(entry.getValue());
            }
            separator = "&";
        }
        return sb.toString();
    }

    @Override
    public Mono<Void> connect(
            Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> messageHandler) {
        this.handler = messageHandler;
        return Mono.empty();
    }

    @Override
    public void setExceptionHandler(Consumer<Throwable> handler) {
        this.exceptionHandler = handler;
    }

    @Override
    public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
        log.debug("同步 MCP sendMessage: jsonrpc={}, class={}", message.jsonrpc(), message.getClass().getSimpleName());
        return Mono.fromCallable(() -> {
            try {
                String requestBody = jsonMapper.writeValueAsString(message);
                log.debug("同步 MCP 请求: {}", requestBody);
                HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(timeout)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(requestBody));
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    requestBuilder.header(entry.getKey(), entry.getValue());
                }
                HttpResponse<String> response = httpClient.send(
                        requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() >= 400) {
                    throw new IOException("HTTP " + response.statusCode() + ": " + response.body());
                }
                String responseBody = response.body();
                log.debug("同步 MCP 响应 (HTTP {}): {}", response.statusCode(), responseBody);
                if (responseBody == null || responseBody.isBlank()) {
                    return null;
                }
                McpSchema.JSONRPCMessage responseMsg = parseResponse(responseBody);
                if (responseMsg != null && handler != null) {
                    handler.apply(Mono.just(responseMsg)).subscribe(
                            ignored -> {},
                            error -> {
                                log.warn("处理 MCP 响应失败", error);
                                if (exceptionHandler != null) {
                                    exceptionHandler.accept(error);
                                }
                            }
                    );
                }
                return null;
            } catch (Exception e) {
                log.warn("同步 MCP 请求失败: {}", e.getMessage());
                if (exceptionHandler != null) {
                    exceptionHandler.accept(e);
                }
                throw new RuntimeException(e);
            }
        }).then();
    }

    private McpSchema.JSONRPCMessage parseResponse(String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> map = jsonMapper.readValue(body, new TypeRef<Map<String, Object>>() {});
        Object error = map.get("error");
        Object result = map.get("result");
        Object method = map.get("method");
        Object id = map.get("id");

        if (error != null || result != null) {
            return jsonMapper.readValue(body, new TypeRef<McpSchema.JSONRPCResponse>() {});
        }
        if (method != null && id != null) {
            return jsonMapper.readValue(body, new TypeRef<McpSchema.JSONRPCRequest>() {});
        }
        if (method != null) {
            return jsonMapper.readValue(body, new TypeRef<McpSchema.JSONRPCNotification>() {});
        }
        log.warn("无法识别的 MCP 响应格式: {}", body);
        return null;
    }

    @Override
    public <T> T unmarshalFrom(Object from, TypeRef<T> type) {
        return jsonMapper.convertValue(from, type);
    }

    @Override
    public Mono<Void> closeGracefully() {
        return Mono.fromRunnable(() -> {
            try {
                httpClient.close();
            } catch (Exception ignored) {
            }
        });
    }
}
