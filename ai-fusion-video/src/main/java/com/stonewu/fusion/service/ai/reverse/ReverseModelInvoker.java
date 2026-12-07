package com.stonewu.fusion.service.ai.reverse;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.ai.AiModel;
import com.stonewu.fusion.service.ai.AiModelService;
import com.stonewu.fusion.service.ai.provider.AiProviderService;
import com.stonewu.fusion.service.ai.provider.AiProviderService.AgentScopeModelProvision;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 结构化模型调用的共享入口。
 * <p>
 * 反推、补全这类「一次性、无工具、无会话」的调用都不需要 Agent 内核，
 * 直接使用 {@link ChatModelBase#stream} 取回完整文本即可。
 * 本组件统一处理三件容易出错的事：输出额度参数互斥、模型实例缓存、超时与错误映射。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReverseModelInvoker {

    /** 单次结构化调用的默认超时。反推 52 秒样片实测约 131 秒，留足余量。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(8);

    private static final int TEXT_MODEL_TYPE = 1;
    private static final int STATUS_ENABLED = 1;

    /**
     * 解析模型输出用的 mapper。
     * <p>
     * 必须容忍未知字段：模型会按提示词里的「可能字段」输出结构体之外的键
     * （例如提示词要求填焦距但 DTO 尚未声明），严格模式会让整批结果解析失败，
     * 表现为「补全失败」而不是「某个字段没生效」。
     */
    private static final ObjectMapper JSON = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private final AiProviderService aiProviderService;
    private final AiModelService aiModelService;

    /** 按模型 ID 缓存实例，配置指纹变化时重建。 */
    private final Map<Long, CachedModel> modelCache = new ConcurrentHashMap<>();

    /**
     * 调用对话模型并返回拼接后的纯文本输出。
     *
     * @param model     对话模型
     * @param messages  消息列表
     * @param maxTokens 本次调用的输出额度
     * @param timeout   超时时间
     * @return 模型输出的完整文本
     */
    public String call(AiModel model, List<Msg> messages, int maxTokens, Duration timeout) {
        ChatModelBase chatModel = resolve(model);
        GenerateOptions.Builder builder = GenerateOptions.builder().temperature(0.2);
        // 方舟等 OpenAI 兼容服务不允许同时出现，按模型配置二选一
        GenerateOptions options = declaresMaxCompletionTokens(model)
                ? builder.maxCompletionTokens(maxTokens).build()
                : builder.maxTokens(maxTokens).build();

        StringBuilder text = new StringBuilder();
        try {
            List<ChatResponse> responses = chatModel
                    .stream(messages, List.<ToolSchema>of(), options)
                    .collectList()
                    .block(timeout);
            if (responses == null) {
                throw new BusinessException(504, "模型调用超时，请缩短内容或稍后重试");
            }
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
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("[ReverseModelInvoker] 模型调用失败: modelId={}", model.getId(), e);
            throw new BusinessException(502, "调用模型失败: " + e.getMessage());
        }
        if (StrUtil.isBlank(text.toString())) {
            throw new BusinessException(502, "模型返回内容为空");
        }
        return text.toString();
    }

    /**
     * 解析并校验可用的对话模型；modelId 为空时取系统默认。
     *
     * @param modelId 模型 ID
     * @return 可用的对话模型
     */
    public AiModel requireChatModel(Long modelId) {
        if (modelId == null) {
            AiModel fallback = aiModelService.getDefaultByType(TEXT_MODEL_TYPE);
            if (fallback == null) {
                throw new BusinessException(400, "未指定模型，且系统未配置默认对话模型");
            }
            return fallback;
        }
        AiModel model = aiModelService.getById(modelId);
        if (model == null) {
            throw new BusinessException(404, "AI 模型不存在: " + modelId);
        }
        if (!Integer.valueOf(TEXT_MODEL_TYPE).equals(model.getModelType())) {
            throw new BusinessException(400, "该操作只支持对话模型");
        }
        if (!Integer.valueOf(STATUS_ENABLED).equals(model.getStatus())) {
            throw new BusinessException(400, "模型未启用: " + model.getName());
        }
        return model;
    }

    /**
     * 读取 classpath 下的提示词文件。
     *
     * @param path 资源路径
     * @return 提示词正文
     */
    public String loadPrompt(String path) {
        try {
            return new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new BusinessException(500, "加载提示词失败: " + path);
        }
    }

    /**
     * 从模型输出中提取 JSON 对象并反序列化。
     * <p>
     * 模型偶尔会用 markdown 代码块或前后缀解释包裹 JSON，这里只截取最外层花括号。
     *
     * @param raw   原始输出
     * @param type  目标类型
     * @param label 日志与报错用的名称
     * @param <T>   目标类型
     * @return 反序列化结果
     */
    public <T> T parseJson(String raw, Class<T> type, String label) {
        String text = raw == null ? "" : raw.trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            log.warn("[ReverseModelInvoker] {} 不是 JSON: {}", label, StrUtil.maxLength(text, 500));
            throw new BusinessException(502, label + "不是合法 JSON，可能是模型输出被截断，请重试");
        }
        try {
            return JSON.readValue(text.substring(start, end + 1), type);
        } catch (JsonProcessingException e) {
            log.warn("[ReverseModelInvoker] {} 解析失败: {}", label, StrUtil.maxLength(text, 800));
            throw new BusinessException(502, label + "解析失败: " + e.getOriginalMessage());
        }
    }

    private ChatModelBase resolve(AiModel model) {
        AgentScopeModelProvision provision = aiProviderService.provisionAgentScopeModel(model);
        CachedModel cached = modelCache.get(model.getId());
        if (cached != null && cached.fingerprint().equals(provision.modelConfigFingerprint())) {
            return cached.model();
        }
        modelCache.put(model.getId(), new CachedModel(
                provision.model(), provision.modelConfigFingerprint()));
        return provision.model();
    }

    private boolean declaresMaxCompletionTokens(AiModel model) {
        String config = model.getConfig();
        if (StrUtil.isBlank(config)) {
            return false;
        }
        try {
            JsonNode node = JSON.readTree(config);
            return node.hasNonNull("maxCompletionTokens") || node.hasNonNull("max_completion_tokens");
        } catch (JsonProcessingException e) {
            log.warn("[ReverseModelInvoker] 模型配置解析失败，按 max_tokens 处理: modelId={}", model.getId());
            return false;
        }
    }

    private record CachedModel(ChatModelBase model, String fingerprint) {
    }
}
