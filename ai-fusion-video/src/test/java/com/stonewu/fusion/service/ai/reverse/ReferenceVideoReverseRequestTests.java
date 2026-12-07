package com.stonewu.fusion.service.ai.reverse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 反推请求体组装的单测（方案 B：原生 HTTP 直连）。
 * <p>
 * 这几条断言盯的是「剧情被改写」的根因变量——{@code video_url.fps}。
 * 兼容层会把这个字段丢掉，一旦回退成 AgentScope 通道，画面还原精度会悄悄退回 1fps，
 * 症状是「剧本把走近+拍肩写成站着指人」，很难归因。因此这里必须钉死：
 * 请求体里带 fps、默认值是 5、超出方舟区间要收敛。
 */
class ReferenceVideoReverseRequestTests {

    private ReferenceVideoReverseService service;

    @BeforeEach
    void setUp() {
        // 只测纯逻辑方法，依赖项留空即可，避免为一个静态序列化断言拉起整条 Spring 链路
        service = new ReferenceVideoReverseService(
                null, null, null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(service, "videoFps", 5.0);
        ReflectionTestUtils.setField(service, "maxTokens", 393216);
    }

    @Test
    @DisplayName("视频块序列化为 video_url 且带 fps 字段")
    void videoPartCarriesFps() {
        ObjectNode part = ReferenceVideoReverseService.videoPart("https://oss/a.mp4", 5.0);

        assertThat(part.path("type").asText()).isEqualTo("video_url");
        JsonNode video = part.path("video_url");
        assertThat(video.path("url").asText()).isEqualTo("https://oss/a.mp4");
        assertThat(video.path("fps").asDouble()).isEqualTo(5.0);
    }

    @Test
    @DisplayName("未指定抽帧率时用配置默认值 5")
    void usesConfiguredFpsByDefault() {
        assertThat(service.resolveVideoFps(null)).isEqualTo(5.0);
    }

    @Test
    @DisplayName("调用方显式指定时优先使用，且在方舟区间内原样透传")
    void honorsExplicitFps() {
        assertThat(service.resolveVideoFps(3f)).isEqualTo(3.0);
        assertThat(service.resolveVideoFps(1f)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("超出方舟区间 [0.2, 5] 的取值会被收敛，避免服务端 400")
    void clampsOutOfRangeFps() {
        assertThat(service.resolveVideoFps(30f)).isEqualTo(5.0);
        assertThat(service.resolveVideoFps(0.05f)).isEqualTo(0.2);
    }

    @Test
    @DisplayName("配置值越界时同样收敛")
    void clampsConfiguredFps() {
        ReflectionTestUtils.setField(service, "videoFps", 12.0);
        assertThat(service.resolveVideoFps(null)).isEqualTo(5.0);
    }
}
