package com.stonewu.fusion.service.ai.provider;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.ai.ApiConfig;
import com.stonewu.fusion.service.ai.proxy.AiProxySupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * OpenAI 兼容协议的流式对话客户端（原生 HTTP）。
 * <p>
 * 为什么不用 AgentScope 的 {@code ChatModelBase}：它把多模态内容块统一抽象成
 * {@code VideoBlock}，但 OpenAI 兼容层只序列化 {@code video_url.url}，
 * 厂商扩展字段（方舟的 {@code video_url.fps}、{@code max_tokens} 上限等）
 * 全部被丢弃。视频反推的还原精度直接取决于抽帧密度，fps 必须能传下去，
 * 因此这类调用改走原生 HTTP，由调用方自己组织请求体。
 * <p>
 * 本类只负责「把请求发出去、把 SSE 增量回调出来、把错误翻译成人能看懂的话」，
 * 不关心业务语义（不提反推、不提镜头），便于其它需要透传私有字段的能力复用。
 */
@Component
@Slf4j
public class OpenAiCompatibleStreamClient {

    private static final ObjectMapper JSON = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    /** 建连超时：视频理解首字节可能很慢，但建连不该慢，卡在这里说明是网络问题。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    /** 错误响应体的最大读入长度，够看到 code/message 即可。 */
    private static final int ERROR_BODY_MAX_CHARS = 600;
    /** 非 data 行的缓冲上限，避免服务端吐 HTML 时把内存撑爆。 */
    private static final int RAW_BUFFER_MAX_CHARS = 2000;

    /** 读超时看门狗：{@link HttpRequest#timeout} 只管到响应头，body 可能无限挂着。 */
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "openai-stream-watchdog");
                thread.setDaemon(true);
                return thread;
            });

    /**
     * 调用目标。
     *
     * @param url      完整补全地址
     * @param apiKey   Bearer 凭证
     * @param apiConfig 代理等出站配置，可为 null
     */
    public record Endpoint(String url, String apiKey, ApiConfig apiConfig) {
    }

    /**
     * 流式调用结果。
     *
     * @param finishReason     stop / length / content_filter；未收到则为 null
     * @param completionTokens 输出 token 数（含推理），未上报则为 -1
     * @param reasoningTokens  其中推理 token 数，未上报则为 -1
     */
    public record StreamOutcome(String finishReason, long completionTokens, long reasoningTokens) {
    }

    /**
     * 发起流式请求，边收边回调。
     *
     * @param endpoint   目标端点
     * @param body       完整请求体，{@code stream} 必须为 true
     * @param timeout    整体超时（含读流），到点强制关闭连接
     * @param onText     正文增量回调；null 表示不关心
     * @param onThinking 推理增量回调；null 表示不关心
     * @return 结束原因与用量
     */
    public StreamOutcome streamChat(Endpoint endpoint, ObjectNode body, Duration timeout,
                                    Consumer<String> onText, Consumer<String> onThinking) {
        if (endpoint == null || StrUtil.isBlank(endpoint.url())) {
            throw new BusinessException(500, "模型端点未解析出有效地址");
        }
        if (StrUtil.isBlank(endpoint.apiKey())) {
            throw new BusinessException(500, "模型缺少 apiKey 配置");
        }
        // 防御：调用方漏写 stream 时按流式补齐，否则会把整段 JSON 当成 SSE 解析
        body.put("stream", true);

        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint.url()))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header("Authorization", "Bearer " + endpoint.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();

        HttpClient client = AiProxySupport.javaHttpClientBuilder(endpoint.apiConfig(), CONNECT_TIMEOUT)
                .build();

        HttpResponse<InputStream> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            log.error("[OpenAiCompatibleStream] 请求失败: url={}", endpoint.url(), e);
            throw new BusinessException(502, "调用模型失败: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(502, "调用模型被中断");
        }

        InputStream stream = response.body();
        if (response.statusCode() != 200) {
            String errorBody = readQuietly(stream);
            log.error("[OpenAiCompatibleStream] 模型返回错误: status={}, body={}",
                    response.statusCode(), errorBody);
            throw new BusinessException(502, "调用模型失败(HTTP " + response.statusCode() + "): "
                    + StrUtil.maxLength(errorBody, ERROR_BODY_MAX_CHARS));
        }

        ScheduledFuture<?> watchdog = WATCHDOG.schedule(() -> closeQuietly(stream),
                timeout.toMillis(), TimeUnit.MILLISECONDS);
        FinishAccumulator accumulator = new FinishAccumulator();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || line.startsWith(":")) {
                    // 空行是事件分隔，冒号开头是注释（部分网关用来保活）
                    continue;
                }
                if (!line.startsWith("data:")) {
                    accumulator.recordRawLine(line);
                    continue;
                }
                String payload = line.substring("data:".length()).trim();
                if (payload.isEmpty()) {
                    continue;
                }
                if ("[DONE]".equals(payload)) {
                    break;
                }
                consumeChunk(payload, accumulator, onText, onThinking);
            }
        } catch (IOException e) {
            // 超时看门狗关闭流、或网络中断都会走到这里
            if (accumulator.sawAnyChunk()) {
                log.warn("[OpenAiCompatibleStream] 流读取中断，保留已收到的内容: {}", e.getMessage());
            } else {
                log.error("[OpenAiCompatibleStream] 流读取失败: url={}", endpoint.url(), e);
                throw new BusinessException(502, "读取模型输出失败: " + e.getMessage());
            }
        } finally {
            watchdog.cancel(false);
            closeQuietly(stream);
        }

        if (!accumulator.sawAnyChunk() && accumulator.hasRaw()) {
            // 服务端没按 SSE 回，而是一整段 JSON 错误体（常见于网关/鉴权失败）
            throw new BusinessException(502, "模型未返回流式数据: "
                    + StrUtil.maxLength(accumulator.rawText(), ERROR_BODY_MAX_CHARS));
        }
        return accumulator.toOutcome();
    }

    private void consumeChunk(String payload, FinishAccumulator accumulator,
                              Consumer<String> onText, Consumer<String> onThinking) {
        JsonNode node;
        try {
            node = JSON.readTree(payload);
        } catch (JsonProcessingException e) {
            log.warn("[OpenAiCompatibleStream] 无法解析的流式片段: {}",
                    StrUtil.maxLength(payload, 200));
            return;
        }
        JsonNode error = node.get("error");
        if (error != null && !error.isNull()) {
            String message = error.path("message").asText(error.toString());
            log.error("[OpenAiCompatibleStream] 流内错误: {}", error);
            throw new BusinessException(502, "模型返回错误: " + message);
        }
        JsonNode usage = node.get("usage");
        if (usage != null && !usage.isNull()) {
            accumulator.recordUsage(usage);
        }
        JsonNode choices = node.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty()) {
            return;
        }
        JsonNode choice = choices.get(0);
        String finishReason = textOf(choice, "finish_reason");
        if (StrUtil.isNotBlank(finishReason)) {
            accumulator.finishReason = finishReason;
        }
        JsonNode delta = choice.get("delta");
        if (delta == null || delta.isNull()) {
            return;
        }
        String content = textOf(delta, "content");
        // 兼容不同厂商的推理字段名：方舟/DeepSeek 用 reasoning_content，部分 OpenAI 兼容端点用 reasoning
        String reasoning = textOf(delta, "reasoning_content");
        if (StrUtil.isEmpty(reasoning)) {
            reasoning = textOf(delta, "reasoning");
        }
        if (accumulator.markChunk()) {
            // 首个增量块：打印 delta 的真实字段名，用于定位推理字段到底叫 reasoning_content / reasoning / thinking / 其它
            StringBuilder fields = new StringBuilder();
            delta.fieldNames().forEachRemaining(f -> fields.append(f).append(','));
            log.info("[OpenAiCompatibleStream] 首块 delta 字段: [{}] 内容示例: {}", fields,
                    StrUtil.maxLength(delta.toString(), 240));
        }
        if (StrUtil.isNotEmpty(reasoning) && onThinking != null) {
            onThinking.accept(reasoning);
        }
        if (StrUtil.isNotEmpty(content) && onText != null) {
            onText.accept(content);
        }
    }

    /** 取文本字段；JSON null 或非文本类型一律当空串，避免 "null" 混进正文。 */
    private String textOf(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : "";
    }

    private String readQuietly(InputStream stream) {
        try {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        } finally {
            closeQuietly(stream);
        }
    }

    private void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // 关闭失败无需处理，连接由 HttpClient 回收
        }
    }

    /** 累积结束原因与用量，同时记录「是否收到过任何 chunk」。 */
    private static final class FinishAccumulator {

        private final StringBuilder raw = new StringBuilder();
        private String finishReason;
        private long completionTokens = -1;
        private long reasoningTokens = -1;
        private boolean sawChunk;

        boolean markChunk() {
            boolean first = !sawChunk;
            sawChunk = true;
            return first;
        }

        boolean sawAnyChunk() {
            return sawChunk;
        }

        void recordRawLine(String line) {
            if (raw.length() < RAW_BUFFER_MAX_CHARS) {
                raw.append(line).append('\n');
            }
        }

        boolean hasRaw() {
            return !raw.isEmpty();
        }

        String rawText() {
            return raw.toString();
        }

        void recordUsage(JsonNode usage) {
            JsonNode completion = usage.get("completion_tokens");
            if (completion != null && completion.isNumber()) {
                completionTokens = completion.asLong();
            }
            JsonNode details = usage.get("completion_tokens_details");
            if (details != null) {
                JsonNode reasoning = details.get("reasoning_tokens");
                if (reasoning != null && reasoning.isNumber()) {
                    reasoningTokens = reasoning.asLong();
                }
            }
        }

        StreamOutcome toOutcome() {
            return new StreamOutcome(finishReason, completionTokens, reasoningTokens);
        }
    }
}
