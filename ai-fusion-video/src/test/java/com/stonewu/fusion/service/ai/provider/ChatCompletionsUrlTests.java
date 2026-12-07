package com.stonewu.fusion.service.ai.provider;

import com.stonewu.fusion.entity.ai.ApiConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 对话补全端点解析的单测。
 * <p>
 * 这段规则同时决定 AgentScope 通道与原生 HTTP 直连通道的地址，
 * 一旦算错就是 404，且两套通路的报错长得完全不一样，排查成本很高。
 */
class ChatCompletionsUrlTests {

    @Test
    @DisplayName("方舟：未配置 apiUrl 时按平台推断根地址，再拼 /api/v3 路径")
    void volcengineWithoutBaseUrl() {
        assertThat(ChatCompletionsUrl.url("volcengine", null, null))
                .isEqualTo("https://ark.cn-beijing.volces.com/api/v3/chat/completions");
    }

    @Test
    @DisplayName("方舟：apiUrl 已含 /api/v3 时不重复拼接")
    void volcengineWithVersionInBaseUrl() {
        assertThat(ChatCompletionsUrl.url("volcengine", "https://ark.cn-beijing.volces.com/api/v3/", null))
                .isEqualTo("https://ark.cn-beijing.volces.com/api/v3/chat/completions");
    }

    @Test
    @DisplayName("兼容平台：autoAppendV1Path 为 false 时不加 /v1")
    void openAiCompatibleWithoutV1() {
        ApiConfig config = new ApiConfig();
        config.setPlatform("openai_compatible");
        config.setAutoAppendV1Path(false);
        assertThat(ChatCompletionsUrl.url("openai_compatible", "https://proxy.local", config))
                .isEqualTo("https://proxy.local/chat/completions");
    }

    @Test
    @DisplayName("兼容平台：默认补 /v1")
    void openAiCompatibleWithV1() {
        ApiConfig config = new ApiConfig();
        config.setPlatform("openai_compatible");
        config.setAutoAppendV1Path(true);
        assertThat(ChatCompletionsUrl.url("openai_compatible", "https://proxy.local", config))
                .isEqualTo("https://proxy.local/v1/chat/completions");
    }

    @Test
    @DisplayName("智谱：走 /api/paas/v4 路径")
    void zhipuPath() {
        assertThat(ChatCompletionsUrl.url("zhipu", "https://open.bigmodel.cn", null))
                .isEqualTo("https://open.bigmodel.cn/api/paas/v4/chat/completions");
    }

    @Test
    @DisplayName("平台为空时按 OpenAI 兼容处理，不抛异常")
    void blankPlatformFallsBackToCompatible() {
        assertThat(ChatCompletionsUrl.url(null, "https://proxy.local", null))
                .isEqualTo("https://proxy.local/v1/chat/completions");
    }
}
