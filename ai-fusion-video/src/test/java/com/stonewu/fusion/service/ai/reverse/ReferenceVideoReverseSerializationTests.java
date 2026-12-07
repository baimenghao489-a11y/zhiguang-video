package com.stonewu.fusion.service.ai.reverse;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 验证 AgentScope 的 OpenAI 兼容通道能把 {@link VideoBlock} 序列化为方舟可识别的
 * {@code video_url} 内容块，并确认模型确实返回视频内容描述。
 * <p>
 * 该用例会发起真实网络请求，通过环境变量 {@code ARK_VIDEO_SMOKE_API_KEY} 显式开启，
 * 未设置时自动跳过，避免污染常规测试流水线。
 */
class ReferenceVideoReverseSerializationTests {

    private static final String API_KEY_ENV = "ARK_VIDEO_SMOKE_API_KEY";
    private static final String BASE_URL_ENV = "ARK_VIDEO_SMOKE_BASE_URL";
    private static final String MODEL_ENV = "ARK_VIDEO_SMOKE_MODEL";
    private static final String VIDEO_ENV = "ARK_VIDEO_SMOKE_VIDEO_URL";

    private static final String DEFAULT_BASE_URL = "https://ark.cn-beijing.volces.com";
    private static final String DEFAULT_MODEL = "deepseek-v4-1-flash-economy-261017";
    private static final String DEFAULT_VIDEO =
            "https://interactive-examples.mdn.mozilla.net/media/cc0-videos/flower.mp4";

    @Test
    void videoBlockIsSerializedAsVideoUrl() {
        String apiKey = System.getenv(API_KEY_ENV);
        assumeTrue(apiKey != null && !apiKey.isBlank(), "未设置 " + API_KEY_ENV + "，跳过真实调用");

        String baseUrl = envOrDefault(BASE_URL_ENV, DEFAULT_BASE_URL);
        String modelName = envOrDefault(MODEL_ENV, DEFAULT_MODEL);
        String videoUrl = envOrDefault(VIDEO_ENV, DEFAULT_VIDEO);

        OpenAIChatModel model = OpenAIChatModel.builder()
                .apiKey(apiKey)
                .modelName(modelName)
                .baseUrl(baseUrl)
                .endpointPath("/api/v3/chat/completions")
                .stream(true)
                .build();

        Msg userMsg = Msg.builder()
                .role(MsgRole.USER)
                .content(List.of(
                        TextBlock.builder().text("Describe the video in one sentence.").build(),
                        VideoBlock.builder().source(new URLSource(videoUrl)).fps(1.0f).build()))
                .build();

        List<ChatResponse> responses = model
                .stream(List.of(userMsg), List.<ToolSchema>of(),
                        GenerateOptions.builder().maxTokens(2048).build())
                .collectList()
                .block(Duration.ofMinutes(3));

        assertTrue(responses != null && !responses.isEmpty(), "模型未返回任何响应");

        StringBuilder text = new StringBuilder();
        for (ChatResponse response : responses) {
            if (response == null || response.getContent() == null) {
                continue;
            }
            for (ContentBlock block : response.getContent()) {
                if (block instanceof TextBlock textBlock && textBlock.getText() != null) {
                    text.append(textBlock.getText());
                }
            }
        }
        System.out.println("[video-smoke] model=" + modelName + " output=" + text);
        assertFalse(text.toString().isBlank(), "模型返回文本为空，可能是 video_url 被丢弃或输出被截断");
    }

    private String envOrDefault(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    /**
     * 用真实反推提示词跑一次完整链路，确认模型能按约定返回可解析的镜头 JSON，
     * 并记录耗时、输出字符数与镜头数，用于判断 8192 输出额度是否够用。
     */
    @Test
    void reversePromptProducesParsableShotJson() throws Exception {
        String apiKey = System.getenv(API_KEY_ENV);
        assumeTrue(apiKey != null && !apiKey.isBlank(), "未设置 " + API_KEY_ENV + "，跳过真实调用");

        String baseUrl = envOrDefault(BASE_URL_ENV, DEFAULT_BASE_URL);
        String modelName = envOrDefault(MODEL_ENV, DEFAULT_MODEL);
        String videoUrl = envOrDefault(VIDEO_ENV + "_LONG",
                "https://media.w3.org/2010/05/sintel/trailer.mp4");

        String systemPrompt = Files.readString(
                Path.of("src/main/resources/prompts/reverse/reference-video-reverse.system.md"),
                StandardCharsets.UTF_8);

        OpenAIChatModel model = OpenAIChatModel.builder()
                .apiKey(apiKey)
                .modelName(modelName)
                .baseUrl(baseUrl)
                .endpointPath("/api/v3/chat/completions")
                .stream(true)
                .build();

        Msg systemMsg = Msg.builder().role(MsgRole.SYSTEM).textContent(systemPrompt).build();
        Msg userMsg = Msg.builder()
                .role(MsgRole.USER)
                .content(List.of(
                        TextBlock.builder()
                                .text("Decompose this reference video into shots and return ONLY "
                                        + "the JSON object described in the system prompt.")
                                .build(),
                        VideoBlock.builder().source(new URLSource(videoUrl)).fps(1.0f).build()))
                .build();

        long startedAt = System.currentTimeMillis();
        GenerateOptions options = GenerateOptions.builder()
                .temperature(0.2)
                .maxTokens(32768)
                .build();
        List<ChatResponse> responses = model
                .stream(List.of(systemMsg, userMsg), List.<ToolSchema>of(), options)
                .collectList()
                .block(Duration.ofMinutes(8));
        long elapsedMs = System.currentTimeMillis() - startedAt;

        assertTrue(responses != null && !responses.isEmpty(), "模型未返回任何响应");
        StringBuilder text = new StringBuilder();
        for (ChatResponse response : responses) {
            if (response == null || response.getContent() == null) {
                continue;
            }
            for (ContentBlock block : response.getContent()) {
                if (block instanceof TextBlock textBlock && textBlock.getText() != null) {
                    text.append(textBlock.getText());
                }
            }
        }

        String raw = text.toString();
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        int shotCount = -1;
        boolean parsable = false;
        if (start >= 0 && end > start) {
            try {
                JsonNode node = new ObjectMapper().readTree(raw.substring(start, end + 1));
                shotCount = node.path("shots").size();
                parsable = shotCount > 0;
            } catch (Exception e) {
                System.out.println("[reverse-smoke] json parse failed: " + e.getMessage());
            }
        }
        System.out.println("[reverse-smoke] elapsedMs=" + elapsedMs
                + " chars=" + raw.length()
                + " parsable=" + parsable
                + " shots=" + shotCount
                + " tail=" + (raw.length() > 200 ? raw.substring(raw.length() - 200) : raw));
        assertTrue(parsable, "模型未返回可解析的镜头 JSON");
    }
}
