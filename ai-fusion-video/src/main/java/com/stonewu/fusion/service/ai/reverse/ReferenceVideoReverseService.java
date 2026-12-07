package com.stonewu.fusion.service.ai.reverse;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.ai.AiModel;
import com.stonewu.fusion.entity.project.Project;
import com.stonewu.fusion.entity.script.DialogueElement;
import com.stonewu.fusion.entity.script.Script;
import com.stonewu.fusion.entity.script.ScriptEpisode;
import com.stonewu.fusion.entity.script.ScriptSceneItem;
import com.stonewu.fusion.entity.storyboard.Storyboard;
import com.stonewu.fusion.entity.storyboard.StoryboardEpisode;
import com.stonewu.fusion.entity.storyboard.StoryboardItem;
import com.stonewu.fusion.entity.storyboard.StoryboardScene;
import com.stonewu.fusion.service.ai.AiModelMultimodalCapabilities;
import com.stonewu.fusion.service.ai.AiModelService;
import com.stonewu.fusion.service.ai.DialogueTextSupport;
import com.stonewu.fusion.service.ai.provider.AiProviderService;
import com.stonewu.fusion.service.ai.provider.AiProviderService.DirectChatEndpoint;
import com.stonewu.fusion.service.ai.provider.OpenAiCompatibleStreamClient;
import com.stonewu.fusion.service.ai.provider.OpenAiCompatibleStreamClient.StreamOutcome;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ApplyRequest;
import com.stonewu.fusion.service.ai.speech.VolcSpeechTranscribeService;
import com.stonewu.fusion.service.ai.speech.VolcSpeechTranscribeService.TranscribeResult;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ApplyResult;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.RefineRequest;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.RefineResult;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ReverseProgress;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ReverseRequest;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ReverseResult;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ReverseShot;
import com.stonewu.fusion.service.project.ProjectService;
import com.stonewu.fusion.service.project.dto.ProjectWorkspaceOverview;
import com.stonewu.fusion.service.script.ScriptService;
import com.stonewu.fusion.service.storyboard.StoryboardService;
import com.stonewu.fusion.service.storage.StorageAccessUrlService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 参考视频反推服务。
 * <p>
 * 与平台其余 AI 能力不同，反推是一次性、无工具、无状态的模型调用：
 * 输入一段视频，输出结构化的镜头卡。因此不经过 Agent 内核，
 * 也不走 AgentScope 的兼容层，而是按厂商原生协议直连（见 {@link OpenAiCompatibleStreamClient}）。
 * <p>
 * 为什么不走兼容层：反推的还原精度取决于抽帧密度，方舟视频理解的抽帧率由
 * {@code video_url.fps} 控制（默认 1）。AgentScope 的 {@code VideoBlock} 在
 * OpenAI 兼容序列化时只保留 url，fps 被丢弃；同时兼容层也拿不到
 * {@code finish_reason}，输出被 {@code max_tokens} 截断时无法给出准确报错。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReferenceVideoReverseService {

    private static final String REVERSE_PROMPT_PATH = "prompts/reverse/reference-video-reverse.system.md";
    private static final String REFINE_PROMPT_PATH = "prompts/reverse/prompt-refine.system.md";
    private static final Duration MODEL_CALL_TIMEOUT = Duration.ofMinutes(8);
    /** 送给模型的临时访问地址有效期，需覆盖一次完整反推（含重试余量） */
    private static final Duration MODEL_ACCESS_URL_TTL = Duration.ofHours(2);
    private static final int MAX_SHOT_COUNT = 60;
    private static final Double TEMPERATURE = 0.2;
    /** 模型已收到请求、正在下载并抽帧的阶段进度。 */
    private static final int MODEL_ANALYZING_PERCENT = 12;
    /** 模型输出结束、开始解析 JSON 的阶段进度。 */
    private static final int PARSE_PERCENT = 96;
    /** 模型输出阶段的进度上限，剩下的留给解析与完成。 */
    private static final int STREAMING_MAX_PERCENT = 92;
    /** 未给期望镜头数时，用于估算进度的默认镜头数（短视频常见切分粒度）。 */
    private static final int DEFAULT_TARGET_SHOTS = 10;
    /**
     * 进度回调节流间隔。模型每秒吐几十个 chunk，逐条写 Redis 既无意义也压垮状态存储，
     * 但「镜头数增加」这种有意义的节点必须立刻上报，不受节流限制。
     */
    private static final long PROGRESS_MIN_INTERVAL_MS = 700L;
    /** 进度片段的最大长度，够看清正在写哪个镜头即可。 */
    private static final int PREVIEW_MAX_CHARS = 260;
    /**
     * 思考内容下发到前端的长度上限。
     * <p>
     * 任务中心要能把模型的思考过程展开看，260 字符只够看一眼尾巴，等于「看不到思考」；
     * 但思考可能有几十 KB，全量塞进 Redis 任务态会撑大轮询响应，取尾部 1200 字符折中。
     */
    private static final int THINKING_PREVIEW_MAX_CHARS = 1200;
    /** 心跳间隔：即使模型全程不吐任何 chunk（推理阶段），也要让前端看到时间在走。 */
    private static final long HEARTBEAT_SECONDS = 5L;
    /**
     * 等待阶段按时间折算进度的斜率（每秒涨多少个百分点）与上限。
     * 实测一次反推约 4-5 分钟，其中大半时间模型在推理/抽帧，没有任何可见输出；
     * 不给时间维度的进度，用户只会看到「12% 卡死」。
     */
    private static final double WAITING_PERCENT_PER_SECOND = 0.7;
    private static final int WAITING_MAX_PERCENT = 60;
    /** 只保留思考内容的尾部用于展示（原量可能几十 KB）。 */
    private static final int THINKING_TAIL_MAX = 4000;
    /**
     * 输出额度兜底值。
     * <p>
     * 反推要一次性返回全部镜头卡（单镜头约 300-400 汉字），且推理模型会先消耗大量
     * reasoning token。A/B 实测 32000 在 10 个镜头左右打满并截断，
     * 换到 393216 后完整返回。方舟对 deepseek-v4 系列实测接受该值（HTTP 200）。
     * <p>
     * 真实取值见 {@code reverse.max-tokens}，便于换模型时按平台上限调整而不用改代码。
     */
    private static final String DEFAULT_MAX_TOKENS = "393216";
    /** 对话式改编的默认输出额度：回话 + 一份局部改写 JSON，16K 足够且远小于反推的几十万上限，避免首字慢。 */
    private static final String DEFAULT_CHAT_MAX_TOKENS = "16384";
    /**
     * 视频抽帧率的默认值与合法区间。
     * <p>
     * 方舟视频理解 {@code video_url.fps} 默认 1，取值范围 [0.2, 5]。
     * 1fps 下 1 秒的镜头只落 1 帧，人物「走近 + 搭肩」这类连续动作会被压成
     * 一个静态姿势，反推出的剧本因此看起来「改了剧情」。A/B 实测 5fps
     * 能稳定还原走位、运镜与切镜边界，因此默认取上限。
     */
    private static final double DEFAULT_VIDEO_FPS = 5.0;
    private static final double MIN_VIDEO_FPS = 0.2;
    private static final double MAX_VIDEO_FPS = 5.0;
    private static final int TEXT_MODEL_TYPE = 1;
    private static final int STATUS_ENABLED = 1;
    /**
     * 反推新建项目时未指定类型/比例的兜底值。
     * <p>
     * 反推的输入是成片，绝大多数是竖屏投放素材，按 9:16 落地比 16:9 更少需要二次修改；
     * 类型给「宣传片」而不是「短剧」，避免把广告素材标成剧情类。
     */
    private static final String DEFAULT_PROJECT_TYPE = "宣传片";
    private static final String DEFAULT_ASPECT_RATIO = "9:16";
    /** 剧本来源类型：2-AI 生成 */
    private static final int SCRIPT_SOURCE_AI = 2;
    /** 拆不出角色名时的兜底角色标识，同时用于判定画外音。 */
    private static final String NARRATOR = "画外音";
    /** 提示词里的花括号台词块，如 {@code {这款我用了一个月}}。 */
    private static final Pattern SPEECH_BLOCK = Pattern.compile("\\{([^{}]*)}");
    /** 花括号前的说话动词；台词被摘掉后它们会变成无宾语的孤立指令，需一并删除。 */
    private static final Pattern SPEECH_VERB = Pattern.compile("(开口说|说台词|念台词|说道)[，,、]?");

    private static final ObjectMapper JSON = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            // 模型输出常把台词/描述里的换行、制表等控制字符原样写进字符串值，
            // 严格 JSON 会报 Illegal unquoted character (CTRL-CHAR)；放行后按字面值解析。
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .build();

    private final AiProviderService aiProviderService;
    private final AiModelService aiModelService;
    private final ProjectService projectService;
    private final StoryboardService storyboardService;
    private final StoryboardCompletenessChecker completenessChecker;
    private final StorageAccessUrlService storageAccessUrlService;
    private final VolcSpeechTranscribeService speechTranscribeService;
    private final ScriptService scriptService;
    private final OpenAiCompatibleStreamClient streamClient;

    /** 视频抽帧率，详见 {@link #DEFAULT_VIDEO_FPS}。 */
    @Value("${reverse.video-fps:" + DEFAULT_VIDEO_FPS + "}")
    private double videoFps;

    /** 单次调用的输出额度。 */
    @Value("${reverse.max-tokens:" + DEFAULT_MAX_TOKENS + "}")
    private int maxTokens;

    /**
     * 对话式改编（闲聊/追问）的输出额度。
     * <p>
     * 复刻反推要一次吐出完整分镜蓝图 JSON，额度给到几十万 token 合理；但对话只是回几句话，
     * 复用同一个几十万的上限会让部分平台按上限预留 KV、首字明显变慢，表现为「卡好久才出字」。
     * 这里单独给聊天一个较小的额度，反推仍用 {@link #maxTokens}。
     */
    @Value("${reverse.chat-max-tokens:" + DEFAULT_CHAT_MAX_TOKENS + "}")
    private int chatMaxTokens;

    /** 反推进度心跳调度器。守护线程，不阻止 JVM 退出。 */
    private static final ScheduledExecutorService HEARTBEAT =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "reverse-progress-heartbeat");
                thread.setDaemon(true);
                return thread;
            });

    // ========== 反推 ==========

    /**
     * 反推参考视频，产出镜头卡（同步版，不带进度回调）。
     *
     * @param request 反推参数
     * @param userId  当前用户 ID
     * @return 镜头卡结果
     */
    public Mono<ReverseResult> reverse(ReverseRequest request, Long userId) {
        return Mono.fromCallable(() -> reverseStreaming(request, userId, null))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 复用反推链路的模型调用能力，执行一次纯文本结构化补全。
     * <p>
     * 复刻工作台需要在不重复下载视频的前提下，把镜头卡进一步整理成蓝图和可替换要素；
     * 这里只暴露最小入口，端点解析、超时、截断判断仍与反推共用一套实现。
     */
    public String callTextModel(Long modelId, String systemPrompt, String userText) {
        AiModel model = requireChatModel(modelId);
        ArrayNode userContent = JSON.createArrayNode();
        userContent.add(textPart(userText));
        return callModel(model, systemPrompt, userContent);
    }

    /**
     * 纯文本 + 参考图补全：复刻工作台在「语义改写」时把用户上传的替换图一并交给模型，
     * 让模型看清要换成什么。图片地址先换成可访问的签名地址，私有桶裸地址会被拒绝。
     */
    public String callTextModel(Long modelId, String systemPrompt, String userText, List<String> imageUrls) {
        AiModel model = requireChatModel(modelId);
        ArrayNode userContent = JSON.createArrayNode();
        userContent.add(textPart(userText));
        if (imageUrls != null) {
            for (String imageUrl : imageUrls) {
                if (StrUtil.isBlank(imageUrl)) {
                    continue;
                }
                String accessible = storageAccessUrlService.toAccessibleUrl(imageUrl, MODEL_ACCESS_URL_TTL);
                userContent.add(imagePart(accessible));
            }
        }
        return callModel(model, systemPrompt, userContent);
    }

    /**
     * 纯文本 + 参考图流式补全：复刻工作台对话式改写需要把回复逐字推给前端，
     * 这里直接透出模型正文/思考增量，调用方按需下发给 SSE。
     */
    public StreamedText streamTextModel(Long modelId, String systemPrompt, String userText,
                                        List<String> imageUrls,
                                        Consumer<String> textDelta, Consumer<String> thinkingDelta) {
        AiModel model = requireChatModel(modelId);
        ArrayNode userContent = JSON.createArrayNode();
        userContent.add(textPart(userText));
        if (imageUrls != null) {
            for (String imageUrl : imageUrls) {
                if (StrUtil.isBlank(imageUrl)) {
                    continue;
                }
                String accessible = storageAccessUrlService.toAccessibleUrl(imageUrl, MODEL_ACCESS_URL_TTL);
                userContent.add(imagePart(accessible));
            }
        }
        DirectChatEndpoint endpoint = aiProviderService.resolveDirectChatEndpoint(model);
        ObjectNode body = buildRequestBody(model, endpoint.modelName(), systemPrompt, userContent, chatMaxTokens);
        StringBuffer text = new StringBuffer();
        StringBuffer thinking = new StringBuffer();
        long startedAt = System.currentTimeMillis();
        StreamOutcome outcome = streamClient.streamChat(
                new OpenAiCompatibleStreamClient.Endpoint(endpoint.url(), endpoint.apiKey(), endpoint.apiConfig()),
                body, MODEL_CALL_TIMEOUT,
                chunk -> {
                    text.append(chunk);
                    if (textDelta != null) {
                        textDelta.accept(chunk);
                    }
                },
                chunk -> {
                    thinking.append(chunk);
                    // 思考内容可能几十 KB，只留尾巴供前端展示
                    if (thinking.length() > THINKING_TAIL_MAX) {
                        thinking.delete(0, thinking.length() - THINKING_TAIL_MAX);
                    }
                    if (thinkingDelta != null) {
                        thinkingDelta.accept(chunk);
                    }
                });
        if (StrUtil.isBlank(text.toString())) {
            throw new BusinessException(502, "模型返回内容为空");
        }
        if ("length".equals(outcome.finishReason())) {
            throw new BusinessException(502, "模型输出达到 max_tokens 上限被截断，请精简修改要求后重试");
        }
        long elapsedMs = System.currentTimeMillis() - startedAt;
        log.info("[ReferenceVideoReverse] 流式补全结束: modelId={}, finishReason={}, reasoningChars={}, textChars={}, reasoningTokens={}, completionTokens={}, 耗时={}ms",
                model.getId(), outcome.finishReason(), thinking.length(), text.length(),
                outcome.reasoningTokens(), outcome.completionTokens(), elapsedMs);
        return new StreamedText(text.toString(), outcome.finishReason());
    }

    /** 流式补全的最终结果。 */
    public record StreamedText(String text, String finishReason) {
    }

    /**
     * 反推参考视频，并在模型输出过程中回调进度。
     * <p>
     * 反推单次可能数分钟，同步接口在前端只能看到一个转圈的「进行中」，
     * 用户无法判断是卡住了还是在正常生成。这里把模型的流式输出切片，
     * 一边累积一边统计「已写完几个镜头」，让调用方（任务服务）把
     * 阶段、进度、片段实时写进任务状态。
     *
     * @param request  反推参数
     * @param userId   当前用户 ID
     * @param listener 进度回调，允许为 null（同步模式）
     * @return 镜头卡结果
     */
    public ReverseResult reverseStreaming(ReverseRequest request, Long userId,
                                          Consumer<ReverseProgress> listener) {
        Consumer<ReverseProgress> progress = listener == null ? ignored -> { } : listener;
        if (request == null) {
            throw new BusinessException(400, "反推请求不能为空");
        }
        String videoUrl = requirePublicHttpUrl(request.videoUrl(), "参考视频地址");
        AiModel model = requireVideoCapableModel(request.modelId());
        progress.accept(new ReverseProgress("准备参考视频", 5, null, 0));
        // 视频由模型服务自行下载：私有桶的裸地址对它一律 AccessDenied，先换成一个带签名的临时地址
        String accessibleVideoUrl = storageAccessUrlService.toAccessibleUrl(videoUrl, MODEL_ACCESS_URL_TTL);

        // 语音转写：方舟视频理解只抽帧不处理音频轨，先用 BigASR 把口播/画外音转成
        // 带说话人与时间戳的文字稿，注入用户消息供模型按镜头对齐台词。
        // 转写失败（ffmpeg 缺失、凭证未配、接口异常）一律降级为无文字稿反推，不阻塞主流程。
        progress.accept(new ReverseProgress("正在转写语音", 9, null, 0));
        TranscribeResult transcript = speechTranscribeService.transcribeVideo(accessibleVideoUrl)
                .orElse(null);
        String transcriptSection = transcript == null
                ? null
                : speechTranscribeService.buildTranscriptSection(transcript);

        String systemPrompt = loadPrompt(REVERSE_PROMPT_PATH);
        double fps = resolveVideoFps(request.frameRate());
        ArrayNode userContent = buildUserContent(accessibleVideoUrl, request, transcriptSection, fps);
        log.info("[ReferenceVideoReverse] 提交模型: modelId={}, fps={}, maxTokens={}, transcript={}",
                model.getId(), fps, maxTokens, StrUtil.isNotBlank(transcriptSection));

        // 模型侧要先把视频下载下来抽帧，首字节可能等几十秒，先把阶段说明推给用户
        progress.accept(new ReverseProgress("模型正在解析视频", MODEL_ANALYZING_PERCENT, null, 0));
        String raw = callModel(model, systemPrompt, userContent,
                resolveTargetShots(request.expectedShotCount()), progress);
        progress.accept(new ReverseProgress("解析镜头卡", PARSE_PERCENT, null, 0));
        ReverseResult result = parseJson(raw, ReverseResult.class, "反推结果");
        if (result == null || result.shots() == null || result.shots().isEmpty()) {
            throw new BusinessException(502, "模型未返回有效的镜头数据，请重试或更换模型");
        }
        if (result.shots().size() > MAX_SHOT_COUNT) {
            throw new BusinessException(502,
                    "模型返回镜头数 " + result.shots().size() + " 超过上限 " + MAX_SHOT_COUNT);
        }
        // 台词归属交给时间轴规则，而不是模型的自由发挥：ASR 有确切时间戳，
        // 能保证「一句只进一个镜头、角色名来自真实说话人」
        result = alignDialogue(result, raw, transcript);
        log.info("[ReferenceVideoReverse] 反推完成: userId={}, modelId={}, shots={}",
                userId, model.getId(), result.shots().size());
        return result;
    }

    /**
     * 用 ASR 时间轴重写每镜台词。
     * <p>
     * 两级策略，缺一不可：
     * <ol>
     *   <li><b>ASR 覆盖到的镜头以 ASR 为准</b>——它有确切时间戳与说话人，能保证「一句只进一个镜头、
     *       角色名来自真实说话人」，这正是现网缺陷（同一句台词写进相邻两镜、全部记成画外音）的根因；</li>
     *   <li><b>ASR 没覆盖的镜头沿用模型台词</b>——ASR 会漏句（背景音小、字幕式口播、语速过快）。
     *       曾经这里一律清空，实测把模型正确识别到的 3 句台词也删了，
     *       反而让完整性检查报「提示词要求说话但台词为空」。</li>
     * </ol>
     * 沿用模型台词时仍要去重：若这句与 ASR 已归属的某句相同（模型把它挪到了相邻镜头），
     * 丢弃模型版本、保留 ASR 版本，从机制上消灭跨镜重复。
     * <p>
     * 只有拿到转写结果才执行；转写失败（ffmpeg 缺失/凭证未配）时原样返回模型给的台词。
     */
    private ReverseResult alignDialogue(ReverseResult result, String raw, TranscribeResult transcript) {
        if (transcript == null || transcript.utterances() == null || transcript.utterances().isEmpty()) {
            return result;
        }
        List<AsrDialogueAligner.ShotRange> ranges = new ArrayList<>(result.shots().size());
        for (ReverseShot shot : result.shots()) {
            ranges.add(new AsrDialogueAligner.ShotRange(shot.startSec(), shot.endSec()));
        }
        AsrDialogueAligner.Alignment alignment =
                AsrDialogueAligner.align(transcript.utterances(), ranges);
        Map<String, String> speakerNames = AsrDialogueAligner.parseSpeakerNames(readTreeQuietly(raw));

        // ASR 已定权的台词正文。用于判定模型台词是否只是「同一句换了镜头」，或只是它的一截碎片
        List<String> asrSpeechTexts = new ArrayList<>();
        for (List<AsrDialogueAligner.Turn> turns : alignment.byShot()) {
            for (AsrDialogueAligner.Turn turn : turns) {
                asrSpeechTexts.add(turn.text());
            }
        }

        List<ReverseShot> aligned = new ArrayList<>(result.shots().size());
        int fromAsr = 0;
        int fromModel = 0;
        int keptFromModel = 0;
        int droppedModel = 0;
        // 提示词里的花括号台词是硬约束：以 ASR 定权后仍有台词的镜头，videoPrompt 里必须出现 {…}，
        // 否则生成阶段人物不发声、平台完整性检查判为阻塞。这里只统计不修正——
        // 用正则改动模型写的提示词容易改坏语义，先把缺口暴露出来再决定是否值得自动补。
        int promptMissingBraces = 0;
        for (int i = 0; i < result.shots().size(); i++) {
            ReverseShot shot = result.shots().get(i);
            String asrDialogue = AsrDialogueAligner.toDialogueText(
                    alignment.turnsOf(i), speakerNames);
            if (StrUtil.isNotBlank(asrDialogue)) {
                fromAsr++;
                List<String> speeches = new ArrayList<>();
                for (AsrDialogueAligner.Turn turn : alignment.turnsOf(i)) {
                    speeches.add(turn.text());
                }
                // 定权后台词变成整句，但提示词里还是模型按镜头写的半句，两者字面对不上会被判「台词未写入提示词」
                String synced = syncPromptSpeech(shot.videoPrompt(), speeches);
                if (StrUtil.isBlank(synced) || !synced.contains("{")) {
                    promptMissingBraces++;
                }
                aligned.add(withDialogueAndPrompt(shot, asrDialogue, synced));
                continue;
            }
            // ASR 没覆盖这一镜：沿用模型台词，但去掉与 ASR 已归属台词重复的句子（含它的一截碎片）
            List<String> kept = new ArrayList<>();
            List<String> redundant = new ArrayList<>();
            for (DialogueTextSupport.Line line : DialogueTextSupport.parse(shot.dialogue())) {
                if (AsrDialogueAligner.isRedundantByAsr(line.speech(), asrSpeechTexts)) {
                    redundant.add(line.speech());
                    droppedModel++;
                    continue;
                }
                String name = AsrDialogueAligner.normalizeSpeaker(line.speaker(), speakerNames);
                kept.add(name == null ? line.text() : name + "：" + line.speech());
                keptFromModel++;
            }
            // 台词删了，提示词里那句花括号还在，就会变成「要求人物说话但没有台词」的阻塞项
            String prompt = stripRedundantSpeech(shot.videoPrompt(), redundant);
            aligned.add(withDialogueAndPrompt(shot,
                    kept.isEmpty() ? null : String.join("\n", kept), prompt));
            if (!kept.isEmpty()) {
                fromModel++;
            }
        }
        int total = result.shots().size();
        log.info("[ReferenceVideoReverse] 对白对齐: utterances={}, ASR归属={}, ASR丢弃={}, "
                        + "以ASR定权镜={}, 沿用模型镜={}({}句), 因重复丢弃模型句={}, 有台词镜={}/{}, "
                        + "提示词缺台词={}, 角色映射={}",
                transcript.utterances().size(), alignment.assigned(), alignment.dropped(),
                fromAsr, fromModel, keptFromModel, droppedModel, fromAsr + fromModel, total,
                promptMissingBraces, speakerNames);
        if (promptMissingBraces > 0) {
            log.warn("[ReferenceVideoReverse] {} 个有台词镜头的 videoPrompt 未含花括号台词，"
                    + "生成时可能不发声", promptMissingBraces);
        }
        return new ReverseResult(result.projectName(), result.category(),
                result.totalDurationSec(), result.videoSummary(), aligned);
    }

    /** 浅拷贝镜头卡并同时替换台词与视频提示词。record 没有 wither，只能显式重建。 */
    private ReverseShot withDialogueAndPrompt(ReverseShot shot, String dialogue, String videoPrompt) {
        return new ReverseShot(shot.index(), shot.startSec(), shot.endSec(), shot.shotType(),
                shot.cameraAngle(), shot.cameraMovement(), shot.transition(), shot.content(),
                shot.subject(), shot.action(), shot.context(), shot.mood(), dialogue,
                shot.onScreenText(), shot.sellingPoint(), videoPrompt,
                shot.negativePrompt(), shot.sound(), shot.focalLength(), shot.cameraEquipment());
    }

    /**
     * 把提示词里的花括号台词替换成 ASR 定权后的台词原文。
     * <p>
     * 为什么必须替换：模型是按镜头写台词的，一镜只写本镜那半句（如 {@code {马上改回去，}}），
     * 而 ASR 定权后该镜拿到的是整句（「马上改回去，不改直接走人！」）。两边字面不一致，
     * 完整性检查会报「台词未写入视频提示词」——实测一次反推产生 6 个阻塞项，
     * 生成时人物念的也是那半句，和剧本对不上。
     * <p>
     * 以 ASR 为准替换，保证「剧本台词 = 提示词台词」这一条硬约束成立；代价是镜头时长可能
     * 不够说完整句，那属于时长校验的 warn，用户可以调时长或删台词，比台词缺失可恢复得多。
     *
     * @param speeches 该镜的 ASR 台词正文，按时间序；多于一个花括号时依次填入
     */
    String syncPromptSpeech(String prompt, List<String> speeches) {
        if (speeches == null || speeches.isEmpty()) {
            return prompt;
        }
        String merged = String.join("；", speeches);
        if (StrUtil.isBlank(prompt)) {
            return "人物开口说{" + merged + "}";
        }
        Matcher matcher = SPEECH_BLOCK.matcher(prompt);
        StringBuilder sb = new StringBuilder();
        boolean filled = false;
        int index = 0;
        while (matcher.find()) {
            // 台词条数少于花括号个数时，多出来的块直接摘掉，避免同一句被念两遍
            String speech = index < speeches.size() ? speeches.get(index) : null;
            index++;
            if (speech == null) {
                matcher.appendReplacement(sb, "");
                continue;
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement("{" + speech + "}"));
            filled = true;
        }
        matcher.appendTail(sb);
        if (!filled) {
            String trimmed = prompt.trim();
            String sep = trimmed.endsWith("。") || trimmed.endsWith("；") || trimmed.endsWith("，")
                    ? "" : "，";
            return trimmed + sep + "开口说{" + merged + "}";
        }
        // 花括号比台词少（同镜两句但提示词只写了一个块）：补上剩下的，
        // 否则第二句只存在于 dialogue、提示词里没有，生成时不会念
        for (int k = index; k < speeches.size(); k++) {
            sb.append("，开口说{").append(speeches.get(k)).append("}");
        }
        return sb.toString();
    }

    /**
     * 从视频提示词里摘掉已被判定为冗余的花括号台词，连同紧邻的「开口说」这类动词。
     * <p>
     * 为什么必须同步清理：台词被去重删掉、提示词里的 {@code {…}} 还在，完整性检查会报
     * 「提示词要求说话但分镜台词为空」（实测一次反推就产生 3 个阻塞项），
     * 生成时模型还会把这段已判定重复的碎片念出来。
     * <p>
     * 只处理能明确对上号的块：花括号内容与冗余句互为子串（≥4 字）才删，
     * 其余花括号原样保留——宁可留一个告警，也不要误删别镜的台词。
     * <p>
     * 包级可见：这段是唯一一处「改写模型提示词」的逻辑，误删范围必须被单测钉住。
     */
    String stripRedundantSpeech(String prompt, List<String> redundant) {
        if (StrUtil.isBlank(prompt) || redundant == null || redundant.isEmpty()) {
            return prompt;
        }
        Matcher matcher = SPEECH_BLOCK.matcher(prompt);
        StringBuilder sb = new StringBuilder();
        boolean changed = false;
        while (matcher.find()) {
            boolean drop = overlapsAnySpeech(matcher.group(1), redundant);
            matcher.appendReplacement(sb, drop ? "" : Matcher.quoteReplacement(matcher.group()));
            changed |= drop;
        }
        if (!changed) {
            return prompt;
        }
        matcher.appendTail(sb);
        String cleaned = SPEECH_VERB.matcher(sb.toString()).replaceAll("");
        // 摘掉台词后常留下「，，」或「， 。」这类残迹，压平一次
        cleaned = cleaned.replaceAll("[，,]{2,}", "，").replaceAll("\\s{2,}", " ").trim();
        return StrUtil.isBlank(cleaned) ? null : cleaned;
    }

    /** 花括号内容是否与被删台词重合：双向包含，短串只认全等（与 AsrDialogueAligner 同口径）。 */
    private boolean overlapsAnySpeech(String block, List<String> redundant) {
        String target = DialogueTextSupport.normalize(block);
        if (target.isEmpty()) {
            return false;
        }
        for (String speech : redundant) {
            String reference = DialogueTextSupport.normalize(speech);
            if (reference.isEmpty()) {
                continue;
            }
            if (target.equals(reference)) {
                return true;
            }
            if (target.length() >= 4 && reference.length() >= 4
                    && (target.contains(reference) || reference.contains(target))) {
                return true;
            }
        }
        return false;
    }

    private JsonNode readTreeQuietly(String raw) {
        if (StrUtil.isBlank(raw)) {
            return null;
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return JSON.readTree(raw.substring(start, end + 1));
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /**
     * 组织用户消息的内容块数组。
     * <p>
     * 顺序有意义：指令 → 语音转写文字稿 → 视频。模型先读到台词时间轴再看画面，
     * 便于把台词按时间区间对齐到镜头；视频块放最后也符合各家多模态的推荐写法。
     */
    private ArrayNode buildUserContent(String videoUrl, ReverseRequest request,
                                       String transcriptSection, double fps) {
        ArrayNode content = JSON.createArrayNode();
        content.add(textPart(buildReverseInstruction(request)));
        if (StrUtil.isNotBlank(transcriptSection)) {
            content.add(textPart(transcriptSection));
        }
        content.add(videoPart(videoUrl, fps));
        return content;
    }

    private ObjectNode textPart(String text) {
        ObjectNode part = JSON.createObjectNode();
        part.put("type", "text");
        part.put("text", text);
        return part;
    }

    /** 图片内容块，供复刻工作台把替换参考图交给模型。 */
    static ObjectNode imagePart(String imageUrl) {
        ObjectNode part = JSON.createObjectNode();
        part.put("type", "image_url");
        ObjectNode image = part.putObject("image_url");
        image.put("url", imageUrl);
        return part;
    }

    /**
     * 视频内容块。{@code fps} 是本方案的核心：它决定方舟对视频的抽帧密度，
     * 也是兼容层唯一传不下去的字段。
     * <p>
     * 包级可见：抽帧率是「剧情被改写」问题的根因变量，单测直接盯住它的序列化结果。
     */
    static ObjectNode videoPart(String videoUrl, double fps) {
        ObjectNode part = JSON.createObjectNode();
        part.put("type", "video_url");
        ObjectNode video = part.putObject("video_url");
        video.put("url", videoUrl);
        video.put("fps", fps);
        return part;
    }

    /**
     * 抽帧率：调用方显式指定优先，否则用 {@code reverse.video-fps}（默认 5）。
     * <p>
     * 超出方舟支持的 [0.2, 5] 区间会被服务端拒绝或静默截断，这里先收敛，
     * 免得用户传个 30 就看到一个语焉不详的 400。
     */
    double resolveVideoFps(Float requested) {
        double fps = requested != null && requested > 0 ? requested : videoFps;
        return Math.min(Math.max(fps, MIN_VIDEO_FPS), MAX_VIDEO_FPS);
    }

    private String buildReverseInstruction(ReverseRequest request) {
        StringBuilder text = new StringBuilder("请拆解这段参考视频，按约定 JSON 输出镜头卡。\n");
        if (StrUtil.isNotBlank(request.projectName())) {
            text.append("- 项目名倾向：").append(request.projectName().trim()).append('\n');
        }
        if (StrUtil.isNotBlank(request.category())) {
            text.append("- 品类：").append(request.category().trim()).append('\n');
        }
        if (StrUtil.isNotBlank(request.platform())) {
            text.append("- 投放平台/风格：").append(request.platform().trim()).append('\n');
        }
        if (request.expectedShotCount() != null && request.expectedShotCount() > 0) {
            text.append("- 期望镜头数不超过：").append(request.expectedShotCount()).append(" 个\n");
        }
        if (StrUtil.isNotBlank(request.extraRequirement())) {
            text.append("- 额外要求：").append(request.extraRequirement().trim()).append('\n');
        }
        text.append("\n只输出 JSON 对象本身，不要任何解释文字或代码块标记。");
        return text.toString();
    }

    // ========== 提示词改写 ==========

    /**
     * 按用户指令改写镜头提示词。
     *
     * @param request 改写请求
     * @return 改写结果
     */
    public Mono<RefineResult> refine(RefineRequest request) {
        return Mono.fromCallable(() -> doRefine(request))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private RefineResult doRefine(RefineRequest request) {
        if (request == null || request.shots() == null || request.shots().isEmpty()) {
            throw new BusinessException(400, "待改写的镜头不能为空");
        }
        if (StrUtil.isBlank(request.instruction())) {
            throw new BusinessException(400, "修改要求不能为空");
        }
        AiModel model = requireChatModel(request.modelId());

        String payload;
        try {
            payload = JSON.writeValueAsString(Map.of("shots", request.shots()));
        } catch (IOException e) {
            throw new BusinessException(500, "序列化镜头数据失败: " + e.getMessage());
        }

        ArrayNode userContent = JSON.createArrayNode();
        userContent.add(textPart("当前分镜数据：\n" + payload
                + "\n\n修改要求：\n" + request.instruction().trim()));

        String raw = callModel(model, loadPrompt(REFINE_PROMPT_PATH), userContent);
        RefineResult result = parseJson(raw, RefineResult.class, "改写结果");
        if (result == null || result.shots() == null || result.shots().isEmpty()) {
            throw new BusinessException(502, "模型未返回有效的改写结果，请重试");
        }
        if (result.shots().size() != request.shots().size()) {
            throw new BusinessException(502, "改写后期数不一致：原 "
                    + request.shots().size() + " 个，返回 " + result.shots().size() + " 个");
        }
        return result;
    }

    // ========== 写入项目与分镜 ==========

    /**
     * 把确认后的镜头卡写入项目与分镜。
     * <p>
     * projectId 为空时新建项目，并自动补齐剧本、分镜、分镜集、场次容器。
     *
     * @param request 写入参数
     * @param userId  当前用户 ID
     * @return 写入结果
     */
    @Transactional
    public ApplyResult apply(ApplyRequest request, Long userId) {
        if (request == null || request.shots() == null || request.shots().isEmpty()) {
            throw new BusinessException(400, "待写入的镜头不能为空");
        }
        List<ReverseShot> shots = request.shots();
        Long projectId = request.projectId();
        if (projectId != null) {
            if (!projectService.canAccessProject(projectId, userId)) {
                throw new BusinessException(403, "无权写入该项目");
            }
        } else {
            projectId = createProject(request, userId);
        }

        ProjectWorkspaceOverview overview = projectService.getWorkspaceOverview(projectId);
        Storyboard storyboard = overview.storyboard();
        if (storyboard == null) {
            overview = projectService.initializeWorkspace(projectId);
            storyboard = overview.storyboard();
        }
        if (storyboard == null) {
            throw new BusinessException(500, "项目分镜容器初始化失败: " + projectId);
        }

        // 分镜能直接生成视频，但「剧本」页读的是另一套表（集/场次），
        // 不写这里用户进项目点剧本只会看到空白页
        fillScriptIfEmpty(overview.script(), request, shots);

        StoryboardEpisode episode = ensureEpisode(storyboard.getId(), request.projectName());

        StoryboardScene scene = StoryboardScene.builder()
                .storyboardId(storyboard.getId())
                .episodeId(episode.getId())
                .sceneNumber("1-1")
                .sceneHeading(StrUtil.blankToDefault(
                        request.sceneHeading(), "参考视频反推场次"))
                .sortOrder(0)
                .status(1)
                .build();

        List<StoryboardItem> items = new ArrayList<>();
        for (int i = 0; i < shots.size(); i++) {
            items.add(toItem(shots.get(i), storyboard.getId(), episode.getId(), i));
        }
        StoryboardScene saved = storyboardService.createSceneWithItems(scene, items);
        // 写入后立即自检：把缺失项在用户离开弹窗前就暴露出来，而不是等到生成视频才发现
        StoryboardCheckDtos.CheckReport report = completenessChecker.checkStoryboard(storyboard.getId());
        log.info("[ReferenceVideoReverse] 写入完成: projectId={}, sceneId={}, items={}, error={}, warn={}",
                projectId, saved.getId(), items.size(),
                report.errorCount(), report.warnCount());
        return new ApplyResult(projectId, storyboard.getId(), episode.getId(), saved.getId(),
                items.size(), report);
    }

    private Long createProject(ApplyRequest request, Long userId) {
        String name = StrUtil.blankToDefault(request.projectName(),
                "参考视频反推 " + java.time.LocalDate.now());
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("source", "reference-video-reverse");
        // 类型与比例放在 properties 里，和「新建项目」弹窗写的是同一套 key，
        // 项目详情页据此渲染；不写就会出现「类型未设置 / 比例未设置」
        properties.put("type", StrUtil.blankToDefault(
                StrUtil.trimToNull(request.projectType()), DEFAULT_PROJECT_TYPE));
        properties.put("aspectRatio", StrUtil.blankToDefault(
                StrUtil.trimToNull(request.aspectRatio()), DEFAULT_ASPECT_RATIO));
        if (StrUtil.isNotBlank(request.sourceVideoUrl())) {
            properties.put("sourceVideoUrl", request.sourceVideoUrl().trim());
        }
        if (StrUtil.isNotBlank(request.category())) {
            properties.put("category", request.category().trim());
        }
        String propertiesJson;
        try {
            propertiesJson = JSON.writeValueAsString(properties);
        } catch (IOException e) {
            throw new BusinessException(500, "序列化项目属性失败: " + e.getMessage());
        }
        Project project = Project.builder()
                .name(name)
                .groupId(request.groupId())
                .description(StrUtil.isBlank(request.category())
                        ? "由参考视频反推生成"
                        : "由参考视频反推生成 · " + request.category().trim())
                .properties(propertiesJson)
                // 画风只需要写预设 key：描述与参考图在生成时按 key 从预设表里取，
                // 不要在这里抄一份到 artStyleDescription/ImagePrompt，画风改了会对不上
                .artStyle(StrUtil.trimToNull(request.artStyle()))
                .build();
        // 显式传 userId：apply 现在也会在反推任务线程里执行，那里没有 SecurityContext
        return projectService.create(project, userId).getId();
    }

    /**
     * 把反推结果同时写进剧本：一集 + 每镜头一场次 + 对白/动作/字幕行。
     * <p>
     * 为什么必须写：新建项目只会建一个空剧本容器（只有标题、0 集 0 场），
     * 而「剧本」页读的是 afv_script_episode / afv_script_scene_item。
     * 只写分镜的话，用户打开项目点「剧本」看到的就是空白页。
     * <p>
     * 只补空容器：反推可以写进已有项目，那种情况剧本里可能已经有内容，不能覆盖。
     */
    private void fillScriptIfEmpty(Script script, ApplyRequest request, List<ReverseShot> shots) {
        if (script == null || script.getId() == null) {
            return;
        }
        List<ScriptSceneItem> existing = scriptService.listScenesByScript(script.getId());
        if (existing != null && !existing.isEmpty()) {
            log.info("[ReferenceVideoReverse] 剧本已有场次，跳过补写: scriptId={}, scenes={}",
                    script.getId(), existing.size());
            return;
        }
        String synopsis = StrUtil.trimToNull(request.videoSummary());
        String episodeTitle = StrUtil.blankToDefault(
                StrUtil.trimToNull(request.projectName()), "第 1 集");
        ScriptEpisode episode = scriptService.saveEpisode(
                script.getId(), 1, episodeTitle, synopsis, null, SCRIPT_SOURCE_AI, 0);

        List<ScriptSceneItem> scenes = new ArrayList<>();
        for (int i = 0; i < shots.size(); i++) {
            ReverseShot shot = shots.get(i);
            if (shot == null || StrUtil.isBlank(shot.content())) {
                continue;
            }
            scenes.add(toSceneItem(shot, i));
        }
        if (!scenes.isEmpty()) {
            // 追加模式：场次编号与排序由 ScriptService 按集内顺序生成
            scriptService.batchSaveSceneItems(episode.getId(), null, scenes, false);
        }

        // 只传要改的字段：ScriptService.update 忽略 null，不会把已有内容抹掉
        Script patch = new Script();
        patch.setId(script.getId());
        patch.setStorySynopsis(synopsis);
        patch.setGenre(StrUtil.trimToNull(request.category()));
        patch.setSourceType(SCRIPT_SOURCE_AI);
        patch.setAiGenerated(true);
        patch.setParsingStatus(2);
        patch.setTotalEpisodes(1);
        patch.setStatus(1);
        patch.setDurationEstimate(estimateMinutes(shots));
        scriptService.update(patch);
        log.info("[ReferenceVideoReverse] 已补写剧本: scriptId={}, episodeId={}, scenes={}",
                script.getId(), episode.getId(), scenes.size());
    }

    /** 由镜头时长估算剧本时长（分钟，向上取整）；没有时间码时返回 null 交给人工补。 */
    private Integer estimateMinutes(List<ReverseShot> shots) {
        BigDecimal maxEnd = null;
        for (ReverseShot shot : shots) {
            if (shot == null || shot.endSec() == null) {
                continue;
            }
            if (maxEnd == null || shot.endSec().compareTo(maxEnd) > 0) {
                maxEnd = shot.endSec();
            }
        }
        if (maxEnd == null || maxEnd.signum() <= 0) {
            return null;
        }
        return Math.max(1, maxEnd.divide(BigDecimal.valueOf(60), 0, java.math.RoundingMode.CEILING).intValue());
    }

    /** 单个镜头 → 剧本场次。场次标题用镜头号+景别，正文用画面描述，行内容用动作/台词/字幕。 */
    private ScriptSceneItem toSceneItem(ReverseShot shot, int index) {
        String heading = "镜头 " + (index + 1)
                + (StrUtil.isNotBlank(shot.shotType()) ? " · " + shot.shotType().trim() : "");
        return ScriptSceneItem.builder()
                .sceneHeading(heading)
                .sceneDescription(StrUtil.trimToNull(shot.content()))
                .dialogues(dialoguesJson(shot))
                .status(1)
                .build();
    }

    /**
     * 镜头卡里的台词/动作/字幕 → 剧本行。
     * <p>
     * 台词按行拆开、逐句定角色：对齐后的 dialogue 是「一行一句」，
     * 一句可能有独立的说话人（两人对话镜头）。整段当成一条会把两句并成一句，
     * 也会丢掉第二句的角色。
     * <p>
     * 类型按角色判定：有明确角色名记对白（type=1），只有「画外音」这类无名声源记画外音（type=3）。
     * 这里曾经无条件写 {@code type("3")}，导致反推出来的剧本里每一句台词都渲染成 V.O.，
     * 前端说话人列全是「画外音」——台词存在但读起来像旁白，是本轮修复的核心问题。
     * <p>
     * 包级可见：台词类型错配是现网数据里能直接看到的缺陷，单测盯住「有角色名必须是 type=1」。
     */
    String dialoguesJson(ReverseShot shot) {
        List<DialogueElement> elements = new ArrayList<>();
        int order = 0;
        if (StrUtil.isNotBlank(shot.action())) {
            elements.add(DialogueElement.builder()
                    .type("2").content(shot.action().trim()).sortOrder(order++).build());
        }
        if (StrUtil.isNotBlank(shot.dialogue())) {
            // 拆句交给 DialogueTextSupport：它同时支持换行与「；」，并且会剔除「说话人N：」这类分轨标记。
            // 这里只按换行拆是不够的——模型偶尔用分号分隔多人台词，那样会把两句并成一条、第二句角色丢失。
            for (DialogueTextSupport.Line line : DialogueTextSupport.parse(shot.dialogue())) {
                boolean named = looksLikeName(line.speaker());
                // 「画外音：xxx」的冒号前是声源标签，去掉才是台词；无标签或叙述性前缀（如
                // 「他转过身对她说：走吧」）则整句保留，否则会把叙述吃掉、只剩半句台词
                String content = named || isNarrator(line.speaker())
                        ? line.speech() : line.text();
                elements.add(DialogueElement.builder()
                        .type(named ? "1" : "3")
                        .character(named ? line.speaker().trim() : NARRATOR)
                        .content(content)
                        .sortOrder(order++)
                        .build());
            }
        }
        if (StrUtil.isNotBlank(shot.onScreenText())) {
            elements.add(DialogueElement.builder()
                    .type("4").content("字幕：" + shot.onScreenText().trim()).sortOrder(order++).build());
        }
        if (elements.isEmpty()) {
            return null;
        }
        try {
            return JSON.writeValueAsString(elements);
        } catch (JsonProcessingException e) {
            log.warn("[ReferenceVideoReverse] 剧本行序列化失败，跳过该镜头对白: {}", e.getMessage());
            return null;
        }
    }

    /** 无名声源：拆不出角色名，或角色名本身就是画外音标记。 */
    private boolean isNarrator(String name) {
        if (StrUtil.isBlank(name)) {
            return true;
        }
        String trimmed = name.trim();
        return NARRATOR.equals(trimmed) || "V.O.".equalsIgnoreCase(trimmed)
                || "VO".equalsIgnoreCase(trimmed) || "OS".equalsIgnoreCase(trimmed);
    }

    /**
     * 冒号前缀是否像角色名。
     * <p>
     * 只在前缀短（不超过 10 字）且不含句读时才算角色，否则整句按画外音处理——
     * 「他转过身对她说：走吧」的冒号前是叙述而不是角色名，当成角色会把台词挂到不存在的人身上。
     */
    private boolean looksLikeName(String prefix) {
        if (StrUtil.isBlank(prefix) || isNarrator(prefix)) {
            return false;
        }
        String name = prefix.trim();
        return name.length() <= 10 && name.indexOf('，') < 0
                && name.indexOf('。') < 0 && name.indexOf(',') < 0;
    }

    private StoryboardEpisode ensureEpisode(Long storyboardId, String title) {
        List<StoryboardEpisode> episodes = storyboardService.listEpisodes(storyboardId);
        if (episodes != null && !episodes.isEmpty()) {
            return episodes.get(0);
        }
        StoryboardEpisode episode = StoryboardEpisode.builder()
                .storyboardId(storyboardId)
                .episodeNumber(1)
                .title(StrUtil.blankToDefault(title, "第 1 集"))
                .sortOrder(0)
                .status(1)
                .build();
        return storyboardService.createEpisode(episode);
    }

    private StoryboardItem toItem(ReverseShot shot, Long storyboardId, Long episodeId, int index) {
        if (shot == null || StrUtil.isBlank(shot.content())) {
            throw new BusinessException(400, "第 " + (index + 1) + " 个镜头缺少画面描述");
        }
        Map<String, Object> custom = new LinkedHashMap<>();
        putIfNotBlank(custom, "negativePrompt", shot.negativePrompt());
        putIfNotBlank(custom, "sellingPoint", shot.sellingPoint());
        putIfNotBlank(custom, "onScreenText", shot.onScreenText());
        putIfNotBlank(custom, "subject", shot.subject());
        putIfNotBlank(custom, "action", shot.action());
        putIfNotBlank(custom, "context", shot.context());
        putIfNotBlank(custom, "mood", shot.mood());
        if (shot.startSec() != null) {
            custom.put("startSec", shot.startSec());
        }
        if (shot.endSec() != null) {
            custom.put("endSec", shot.endSec());
        }
        String customJson = null;
        if (!custom.isEmpty()) {
            try {
                customJson = JSON.writeValueAsString(custom);
            } catch (IOException e) {
                throw new BusinessException(500, "序列化镜头扩展数据失败: " + e.getMessage());
            }
        }

        return StoryboardItem.builder()
                .storyboardId(storyboardId)
                .storyboardEpisodeId(episodeId)
                .sortOrder(index)
                .shotNumber(String.valueOf(index + 1))
                .content(shot.content().trim())
                .shotType(trimToNull(shot.shotType()))
                .cameraAngle(trimToNull(shot.cameraAngle()))
                .cameraMovement(trimToNull(shot.cameraMovement()))
                .transition(trimToNull(shot.transition()))
                .dialogue(trimToNull(shot.dialogue()))
                .sound(trimToNull(shot.sound()))
                .focalLength(trimToNull(shot.focalLength()))
                .cameraEquipment(trimToNull(shot.cameraEquipment()))
                .duration(resolveDuration(shot))
                .sceneExpectation(trimToNull(shot.videoPrompt()))
                .videoPrompt(trimToNull(shot.videoPrompt()))
                .customData(customJson)
                .aiGenerated(true)
                .status(1)
                .build();
    }

    private BigDecimal resolveDuration(ReverseShot shot) {
        if (shot.startSec() != null && shot.endSec() != null) {
            BigDecimal duration = shot.endSec().subtract(shot.startSec());
            if (duration.signum() > 0) {
                return duration;
            }
        }
        return null;
    }

    private void putIfNotBlank(Map<String, Object> target, String key, String value) {
        if (StrUtil.isNotBlank(value)) {
            target.put(key, value.trim());
        }
    }

    private String trimToNull(String value) {
        return StrUtil.isBlank(value) ? null : value.trim();
    }

    // ========== 模型调用 ==========

    /**
     * 组装请求体。
     * <p>
     * 方舟等 OpenAI 兼容服务不允许 max_tokens 与 max_completion_tokens 同时出现，
     * 因此按模型配置选择其一，规则与 provider 层保持一致。
     */
    private ObjectNode buildRequestBody(AiModel model, String modelName, String systemPrompt,
                                        ArrayNode userContent, int maxTokens) {
        ObjectNode body = JSON.createObjectNode();
        body.put("model", modelName);
        body.put("stream", true);
        // 让服务端在收尾块回传 usage（含 reasoning_tokens），便于定位「思考是没开还是没透传」。
        ObjectNode streamOptions = body.putObject("stream_options");
        streamOptions.put("include_usage", true);
        ArrayNode messages = body.putArray("messages");
        if (StrUtil.isNotBlank(systemPrompt)) {
            ObjectNode system = messages.addObject();
            system.put("role", "system");
            system.put("content", systemPrompt);
        }
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        user.set("content", userContent);
        body.put("temperature", TEMPERATURE);
        if (declaresMaxCompletionTokens(model)) {
            body.put("max_completion_tokens", maxTokens);
        } else {
            body.put("max_tokens", maxTokens);
        }
        // 支持思考的模型若不显式开启，会退回「非思考」模式：不吐 reasoning_content、
        // 推理在服务端默默做完后正文一次性返回。方舟这条链路开启思考用的是 include_reasoning，
        // 与 provider 层 OpenAiCompatibleAiProvider 保持一致；若配置里还显式给了 reasoning_effort 再带上。
        if (Boolean.TRUE.equals(model.getSupportReasoning())) {
            body.put("include_reasoning", true);
            String reasoningEffort = resolveReasoningEffort(model);
            if (StrUtil.isNotBlank(reasoningEffort)) {
                body.put("reasoning_effort", reasoningEffort);
            }
        }
        return body;
    }

    /** 取思考档位：优先模型 config 里显式配置的 reasoningEffort，否则取能力列表的第一档（最快）。 */
    private String resolveReasoningEffort(AiModel model) {
        if (!Boolean.TRUE.equals(model.getSupportReasoning())) {
            return null;
        }
        String config = model.getConfig();
        if (StrUtil.isNotBlank(config)) {
            try {
                JsonNode node = JSON.readTree(config);
                JsonNode effort = node.get("reasoningEffort");
                if (effort == null) {
                    effort = node.get("reasoning_effort");
                }
                if (effort != null && effort.isTextual() && StrUtil.isNotBlank(effort.asText())) {
                    return effort.asText();
                }
            } catch (JsonProcessingException ignored) {
                // 配置解析失败按默认档位处理
            }
        }
        List<String> levels = model.getReasoningEffortLevels();
        return levels != null && !levels.isEmpty() ? levels.get(0) : null;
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
            log.warn("[ReferenceVideoReverse] 模型配置解析失败，按 max_tokens 处理: modelId={}", model.getId());
            return false;
        }
    }

    private String callModel(AiModel model, String systemPrompt, ArrayNode userContent) {
        return callModel(model, systemPrompt, userContent, DEFAULT_TARGET_SHOTS, ignored -> { });
    }

    /**
     * 流式调用模型并累积完整输出，同时在输出过程中上报进度。
     * <p>
     * 不等整段返回再上报的原因：反推要等全部镜头写完才有结果，但用户需要看到
     * 「已经在写第几个镜头」。这里每收到一个增量就把累积文本交给
     * {@link ProgressReporter}，由它扫描已完成的镜头对象、按节流规则回调。
     * <p>
     * 走原生 HTTP 而不是 AgentScope 兼容层，是为了把 {@code video_url.fps} 与
     * {@code max_tokens} 原样送到服务端，并拿到 {@code finish_reason} 判断是否被截断。
     *
     * @param targetShots 期望镜头数，仅用于把「已写几个」折算成百分比
     */
    private String callModel(AiModel model, String systemPrompt, ArrayNode userContent,
                             int targetShots, Consumer<ReverseProgress> progress) {
        DirectChatEndpoint endpoint = aiProviderService.resolveDirectChatEndpoint(model);
        ObjectNode body = buildRequestBody(model, endpoint.modelName(), systemPrompt, userContent, maxTokens);
        // 两个缓冲区都可能被心跳线程读，用线程安全的 StringBuffer
        StringBuffer text = new StringBuffer();
        StringBuffer thinking = new StringBuffer();
        ProgressReporter reporter = new ProgressReporter(progress, targetShots);
        // 推理模型前几分钟只在思考、不吐正文，甚至整段时间一个 chunk 都没有；
        // 心跳让「还在跑」这件事可见，否则前端只能停在首帧进度上干等
        ScheduledFuture<?> heartbeat = HEARTBEAT.scheduleAtFixedRate(
                () -> reporter.onHeartbeat(text.toString(), thinking.toString()),
                HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        StreamOutcome outcome;
        try {
            outcome = streamClient.streamChat(
                    new OpenAiCompatibleStreamClient.Endpoint(
                            endpoint.url(), endpoint.apiKey(), endpoint.apiConfig()),
                    body,
                    MODEL_CALL_TIMEOUT,
                    chunk -> {
                        text.append(chunk);
                        reporter.onChunk(text.toString(), thinking.toString(), false);
                    },
                    chunk -> {
                        thinking.append(chunk);
                        // 思考内容可能几十 KB，只留尾巴够展示即可，避免反复全量复制
                        if (thinking.length() > THINKING_TAIL_MAX) {
                            thinking.delete(0, thinking.length() - THINKING_TAIL_MAX);
                        }
                        reporter.onChunk(text.toString(), thinking.toString(), true);
                    });
        } finally {
            heartbeat.cancel(false);
        }

        log.info("[ReferenceVideoReverse] 模型调用结束: modelId={}, finishReason={}, "
                        + "completionTokens={}, reasoningTokens={}, chars={}",
                model.getId(), outcome.finishReason(), outcome.completionTokens(),
                outcome.reasoningTokens(), text.length());

        if (StrUtil.isBlank(text.toString())) {
            throw new BusinessException(502, "模型返回内容为空");
        }
        // 截断必须单独报错：此时 JSON 一定不完整，若交给 parseJson 会得到
        // 「不是合法 JSON」这种误导性提示，用户会以为是视频有问题
        if ("length".equals(outcome.finishReason())) {
            throw new BusinessException(502, "模型输出达到 max_tokens 上限被截断（"
                    + maxTokens + " token，其中推理 " + outcome.reasoningTokens()
                    + "），请缩短视频时长或调高 reverse.max-tokens 后重试");
        }
        return text.toString();
    }

    private AiModel requireVideoCapableModel(Long modelId) {
        AiModel model = requireChatModel(modelId);
        AiModelMultimodalCapabilities.validateUpload(
                model, "video/mp4", AiModelMultimodalCapabilities.TRANSPORT_URL);
        return model;
    }

    private AiModel requireChatModel(Long modelId) {
        Long resolvedId = modelId;
        if (resolvedId == null) {
            AiModel fallback = aiModelService.getDefaultByType(TEXT_MODEL_TYPE);
            if (fallback == null) {
                throw new BusinessException(400, "未指定模型，且系统未配置默认对话模型");
            }
            return fallback;
        }
        AiModel model = aiModelService.getById(resolvedId);
        if (model == null) {
            throw new BusinessException(404, "AI 模型不存在: " + resolvedId);
        }
        if (!Integer.valueOf(TEXT_MODEL_TYPE).equals(model.getModelType())) {
            throw new BusinessException(400, "反推只支持对话模型");
        }
        if (!Integer.valueOf(STATUS_ENABLED).equals(model.getStatus())) {
            throw new BusinessException(400, "模型未启用: " + model.getName());
        }
        return model;
    }

    private String requirePublicHttpUrl(String url, String fieldName) {
        String value = StrUtil.trimToEmpty(url);
        if (value.isEmpty()) {
            throw new BusinessException(400, fieldName + "不能为空");
        }
        try {
            URI uri = URI.create(value);
            if (!("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()))
                    || StrUtil.isBlank(uri.getHost())) {
                throw new IllegalArgumentException("unsupported");
            }
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, fieldName + "必须是公网可访问的 HTTP(S) 地址");
        }
        return value;
    }

    private String loadPrompt(String path) {
        try {
            return new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new BusinessException(500, "加载提示词失败: " + path);
        }
    }

    private <T> T parseJson(String raw, Class<T> type, String label) {
        String text = raw == null ? "" : raw.trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            log.warn("[ReferenceVideoReverse] {} 不是 JSON: {}", label, StrUtil.maxLength(text, 500));
            throw new BusinessException(502, label + "不是合法 JSON，可能是模型输出被截断，请缩短视频时长后重试");
        }
        String json = text.substring(start, end + 1);
        try {
            return JSON.readValue(json, type);
        } catch (JsonProcessingException e) {
            log.warn("[ReferenceVideoReverse] {} 解析失败: {}", label, StrUtil.maxLength(json, 800));
            throw new BusinessException(502, label + "解析失败: " + e.getOriginalMessage());
        }
    }

    // ========== 流式进度 ==========

    private int resolveTargetShots(Integer expectedShotCount) {
        if (expectedShotCount != null && expectedShotCount > 0) {
            return Math.min(expectedShotCount, MAX_SHOT_COUNT);
        }
        return DEFAULT_TARGET_SHOTS;
    }

    /**
     * 从「不完整的 JSON 文本」里数出已经写完的镜头对象。
     * <p>
     * 不能等 JSON 合法再解析：模型是一次性吐完整段的，中途永远不合法。
     * 因此直接扫描 {@code "shots"} 数组内成对的顶层花括号，字符串与转义要跳过，
     * 否则镜头描述里的花括号会把计数带偏。
     * <p>
     * 包级可见：反推进度解析是最容易出错的一段逻辑，单测直接验证。
     */
    static ShotScan scanShots(String text) {
        if (StrUtil.isBlank(text)) {
            return new ShotScan(0, 0);
        }
        int shotsKey = text.indexOf("\"shots\"");
        if (shotsKey < 0) {
            return new ShotScan(0, 0);
        }
        int arrayStart = text.indexOf('[', shotsKey);
        if (arrayStart < 0) {
            return new ShotScan(0, 0);
        }
        int depth = 0;
        int completed = 0;
        int lastObjectEnd = arrayStart + 1;
        boolean inString = false;
        boolean escaped = false;
        for (int i = arrayStart + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                if (depth > 0) {
                    depth--;
                    if (depth == 0) {
                        completed++;
                        lastObjectEnd = i + 1;
                    }
                }
            } else if (c == ']' && depth == 0) {
                break;
            }
        }
        return new ShotScan(completed, lastObjectEnd);
    }

    /** 只取「当前正在写、还没闭合」的那一段，让用户看到最新的镜头内容而不是开头。 */
    static String previewOf(String text, int lastObjectEnd) {
        String segment = lastObjectEnd > 0 && lastObjectEnd < text.length()
                ? text.substring(lastObjectEnd)
                : text;
        if (StrUtil.isBlank(segment)) {
            segment = text;
        }
        String normalized = segment.replaceAll("\\s+", " ").trim();
        if (StrUtil.isBlank(normalized)) {
            return null;
        }
        if (normalized.length() > PREVIEW_MAX_CHARS) {
            normalized = "…" + normalized.substring(normalized.length() - PREVIEW_MAX_CHARS);
        }
        return normalized;
    }

    /** 已写完的镜头对象数与最后一个对象结束位置。 */
    record ShotScan(int completed, int lastObjectEnd) {
    }

    /** 思考内容的展示片段：压成单行，超长取尾巴。 */
    static String tailOf(String source, String prefix) {
        return tailOf(source, prefix, PREVIEW_MAX_CHARS);
    }

    /** 取尾部 {@code maxChars} 个字符并压缩空白，用于把思考内容下发给前端。 */
    static String tailOf(String source, String prefix, int maxChars) {
        if (StrUtil.isBlank(source)) {
            return null;
        }
        String normalized = source.replaceAll("\\s+", " ").trim();
        if (normalized.length() > maxChars) {
            normalized = "…" + normalized.substring(normalized.length() - maxChars);
        }
        return prefix + normalized;
    }

    /**
     * 把模型流式输出折算成用户可读的进度，并按节流规则回调。
     * <p>
     * 两条进度来源取较大值：
     * <ul>
     *   <li><b>镜头数</b>——真实进展，按「已写完几个 / 目标镜头数」折算；</li>
     *   <li><b>等待时间</b>——推理模型可能几分钟不吐正文，只靠镜头数就会显示卡死。
     *       这里按 {@link #WAITING_PERCENT_PER_SECOND} 缓慢爬到 {@link #WAITING_MAX_PERCENT}，
     *       一旦真实镜头出现就让位给真实进度。</li>
     * </ul>
     * 百分比单调不减，防止估算偏差导致进度回退。阶段文案始终带上已等待秒数，
     * 让用户能判断「是在跑还是在卡住」。
     */
    private static final class ProgressReporter {

        private final Consumer<ReverseProgress> sink;
        private final int targetShots;
        private final long startedAt = System.currentTimeMillis();
        private long lastEmitAt;
        private int lastShots = -1;
        private int lastPercent;
        private boolean emitted;
        private boolean sawText;
        private boolean sawThinking;

        ProgressReporter(Consumer<ReverseProgress> sink, int targetShots) {
            this.sink = sink;
            this.targetShots = Math.max(1, targetShots);
        }

        /**
         * 收到模型输出片段。
         *
         * @param text          累积正文
         * @param thinking      累积思考内容（推理模型）
         * @param thinkingOnly  本次增量只有思考、没有正文
         */
        void onChunk(String text, String thinking, boolean thinkingOnly) {
            if (!thinkingOnly) {
                sawText = true;
            } else {
                sawThinking = true;
            }
            ShotScan scan = scanShots(text);
            long now = System.currentTimeMillis();
            boolean advanced = scan.completed() > lastShots;
            if (!advanced && emitted && now - lastEmitAt < PROGRESS_MIN_INTERVAL_MS) {
                return;
            }
            String preview = sawText
                    ? previewOf(text, scan.lastObjectEnd())
                    : tailOf(thinking, "思考中：", THINKING_PREVIEW_MAX_CHARS);
            emit(scan.completed(), preview);
        }

        /** 心跳：模型很久没有任何输出时，也要推进等待时间与阶段文案。 */
        void onHeartbeat(String text, String thinking) {
            long now = System.currentTimeMillis();
            if (emitted && now - lastEmitAt < HEARTBEAT_SECONDS * 1000 / 2) {
                return;
            }
            ShotScan scan = scanShots(text);
            // 思考阶段也要把思考内容带给前端：任务中心据此展开「思考」块，
            // 只回一句「正在推理」等于用户仍然看不到模型在想什么
            String preview = sawText
                    ? previewOf(text, scan.lastObjectEnd())
                    : StrUtil.isBlank(thinking)
                        ? null
                        : tailOf(thinking, "思考中：", THINKING_PREVIEW_MAX_CHARS);
            emit(scan.completed(), preview);
        }

        private void emit(int shots, String preview) {
            int percent = percentOf(shots);
            lastShots = shots;
            lastEmitAt = System.currentTimeMillis();
            lastPercent = percent;
            emitted = true;
            sink.accept(new ReverseProgress(stageOf(shots), percent, preview, shots));
        }

        private int percentOf(int shots) {
            long elapsedSeconds = (System.currentTimeMillis() - startedAt) / 1000;
            int waiting = MODEL_ANALYZING_PERCENT
                    + (int) Math.round(WAITING_PERCENT_PER_SECOND * elapsedSeconds);
            waiting = Math.min(waiting, WAITING_MAX_PERCENT);
            int ratio = Math.min(shots, targetShots);
            int byShots = MODEL_ANALYZING_PERCENT
                    + (int) Math.round((double) (STREAMING_MAX_PERCENT - MODEL_ANALYZING_PERCENT)
                    * ratio / targetShots);
            int percent = Math.max(Math.max(waiting, byShots), lastPercent);
            return Math.min(percent, STREAMING_MAX_PERCENT);
        }

        private String stageOf(int shots) {
            long elapsedSeconds = (System.currentTimeMillis() - startedAt) / 1000;
            String waited = "已等待 " + elapsedSeconds + " 秒";
            if (shots > 0) {
                return "已识别 " + shots + " 个镜头，继续生成中（" + waited + "）";
            }
            if (sawThinking || sawText) {
                return "模型正在推理并组织镜头（" + waited + "）";
            }
            return "模型正在解析视频（" + waited + "）";
        }
    }
}
