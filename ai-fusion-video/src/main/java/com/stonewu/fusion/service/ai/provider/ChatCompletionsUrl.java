package com.stonewu.fusion.service.ai.provider;

import cn.hutool.core.util.StrUtil;
import com.stonewu.fusion.entity.ai.ApiConfig;

import java.util.Locale;

/**
 * OpenAI 兼容协议的「对话补全」端点解析。
 * <p>
 * 抽成独立工具是为了让两条调用链共用同一套地址规则：
 * <ul>
 *   <li>AgentScope / Spring AI 通道（{@link OpenAiCompatibleAiProvider}）；</li>
 *   <li>反推这类需要透传厂商私有字段（如 {@code video_url.fps}）而走原生 HTTP 的通道。</li>
 * </ul>
 * 地址规则一旦分叉，就会出现「Agent 能跑、反推 404」这种极难排查的问题。
 */
public final class ChatCompletionsUrl {

    private static final String DEFAULT_ROOT_BASE_URL = "https://api.openai.com";

    private ChatCompletionsUrl() {
    }

    /**
     * 拼出可直接 POST 的完整地址。
     * <p>
     * 与 {@link #completionsPath} 的唯一差别：配置里已经把版本段写进 baseUrl
     * （如 {@code https://ark.cn-beijing.volces.com/api/v3}）时不再重复拼接，
     * 否则会得到 {@code /api/v3/api/v3/chat/completions}。
     */
    public static String url(String platform, String baseUrl, ApiConfig apiConfig) {
        String root = rootBaseUrl(platform, baseUrl);
        String path = completionsPath(platform, apiConfig);
        if (StrUtil.isBlank(root)) {
            return path;
        }
        String rootLower = root.toLowerCase(Locale.ROOT);
        String pathLower = path.toLowerCase(Locale.ROOT);
        if (rootLower.equals(pathLower)) {
            return root;
        }
        // 配置里的 baseUrl 可能已经写了版本段（/api/v3、/v1），此时只补剩下的部分：
        // 按路径的从长到短前缀逐个试，命中就拼接尾段，避免出现 /api/v3/api/v3/...
        String[] segments = pathLower.split("/");
        for (int n = segments.length - 1; n >= 1; n--) {
            String prefix = String.join("/", java.util.Arrays.copyOfRange(segments, 0, n));
            if (StrUtil.isBlank(prefix)) {
                continue;
            }
            if (rootLower.endsWith(prefix)) {
                return root + path.substring(prefix.length());
            }
        }
        return root + path;
    }

    /** 根地址：未配置时按平台推断，配置了就去掉尾部斜杠。 */
    public static String rootBaseUrl(String platform, String baseUrl) {
        if (StrUtil.isNotBlank(baseUrl)) {
            return baseUrl.trim().replaceAll("/+$", "");
        }
        return inferRootBaseUrl(platform);
    }

    /** 对话补全的路径段。 */
    public static String completionsPath(String platform, ApiConfig apiConfig) {
        return switch (normalizePlatform(platform)) {
            case "zhipu" -> "/api/paas/v4/chat/completions";
            case "volcengine" -> "/api/v3/chat/completions";
            default -> shouldAutoAppendV1Path(platform, apiConfig)
                    ? "/v1/chat/completions"
                    : "/chat/completions";
        };
    }

    private static boolean shouldAutoAppendV1Path(String platform, ApiConfig apiConfig) {
        if (!"openai_compatible".equals(normalizePlatform(platform))) {
            return true;
        }
        return apiConfig == null || !Boolean.FALSE.equals(apiConfig.getAutoAppendV1Path());
    }

    private static String normalizePlatform(String platform) {
        return StrUtil.isBlank(platform) ? "openai_compatible" : platform.trim().toLowerCase(Locale.ROOT);
    }

    private static String inferRootBaseUrl(String platform) {
        return switch (normalizePlatform(platform)) {
            case "deepseek" -> "https://api.deepseek.com";
            case "zhipu" -> "https://open.bigmodel.cn";
            case "volcengine" -> "https://ark.cn-beijing.volces.com";
            case "moonshot" -> "https://api.moonshot.cn";
            case "siliconflow" -> "https://api.siliconflow.cn";
            case "newapi" -> "https://docs.newapi.ai";
            case "openai", "openai_compatible" -> DEFAULT_ROOT_BASE_URL;
            default -> DEFAULT_ROOT_BASE_URL;
        };
    }
}
