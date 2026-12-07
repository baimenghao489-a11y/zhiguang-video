package com.stonewu.fusion.service.ai.tool.generation;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.entity.ai.AiModel;
import com.stonewu.fusion.entity.generation.VideoItem;
import com.stonewu.fusion.entity.generation.VideoTask;
import com.stonewu.fusion.entity.storyboard.Storyboard;
import com.stonewu.fusion.entity.storyboard.StoryboardItem;
import com.stonewu.fusion.service.ai.AiModelService;
import com.stonewu.fusion.service.ai.DialogueTextSupport;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.ai.ToolExecutor;
import com.stonewu.fusion.service.ai.tool.ToolResourceAccessGuard;
import com.stonewu.fusion.service.asset.StoryboardReferenceAssetResolver;
import com.stonewu.fusion.service.asset.SubjectImageBinder;
import com.stonewu.fusion.service.generation.GenerationModelCapabilityService;
import com.stonewu.fusion.service.generation.video.VideoGenerationService;
import com.stonewu.fusion.service.generation.video.consumer.VideoGenerationConsumer;
import com.stonewu.fusion.service.storyboard.StoryboardService;
import com.stonewu.fusion.service.storyboard.StoryboardShotMaterialService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * AI 生视频工具（generate_video）
 * <p>
 * 职责：解析参数 → 构建 VideoTask → 提交到队列并同步等待结果。
 * <p>
 * 排队、并发控制、策略路由等全部由 {@link VideoGenerationConsumer} 统一处理，
 * 本工具通过 {@link VideoGenerationConsumer#submitAndWait} 复用其完整流程。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class GenerateVideoToolExecutor implements ToolExecutor {

    /** 模型类型常量：视频生成 */
    private static final int MODEL_TYPE_VIDEO = 3;

    /** 同步等待超时时间（10 分钟，视频生成耗时较长） */
    // 同步等待上限：批量场景下任务会在队列排队（受模型并发上限约束），取与图片工具一致的 30 分钟
    private static final long WAIT_TIMEOUT_MS = 30 * 60 * 1000L;

    private final AiModelService aiModelService;
    private final VideoGenerationService videoGenerationService;
    private final VideoGenerationConsumer videoGenerationConsumer;
    private final GenerationModelCapabilityService generationModelCapabilityService;
    private final StoryboardService storyboardService;
    private final StoryboardReferenceAssetResolver referenceAssetResolver;
    private final StoryboardShotMaterialService shotMaterialService;
    private final ToolResourceAccessGuard accessGuard;

    /** 复刻模式：prefer-有原片素材时优先多模态参考复刻；off-只用首帧/文本模式 */
    @Value("${shot-material.replicate-mode:prefer}")
    private String replicateMode;

    @Override
    public String getToolName() {
        return "generate_video";
    }

    @Override
    public String getDisplayName() {
        return "AI 生成视频";
    }

    @Override
    public String getToolDescription() {
        AiModel model = resolvePreferredModelOrNull();
        GenerationModelCapabilityService.VideoModelCapability capability = model != null
                ? generationModelCapabilityService.resolveVideoCapability(model)
                : null;

        String modeHint = "";
        if (capability != null && capability.exclusiveInputModes()) {
            modeHint = """

                    ⚠️ 模式互斥提示：
                    - 当前模型的【首帧/首尾帧模式】与【多模态参考模式】互斥，只能二选一
                    - 选择建议：
                      • 有明确的起始画面（如连续镜头衔接）→ 用首帧/首尾帧模式
                      • 有角色设定、风格参考但无固定首帧 → 用多模态参考模式
                      • 不要同时传 firstFrameImageUrl 和 referenceImageUrls
                    - 系统会自动检测冲突并选择更合适的模式，但为了最佳效果请主动选对""";
        }

        String capabilityText = describeCurrentModelCapability();

        return """
                生成AI视频。根据提示词和可选的参考图片生成视频片段。

                适用场景：
                1. 为分镜镜头生成视频：根据画面描述、运镜指令和参考首帧图生成视频
                2. 文本生成视频：纯文字描述生成视频
                3. 多模态参考生视频：传入角色/道具/场景的参考图片、参考视频、参考音频，提升画面中人物和物品的一致性

                重要提示：
                - 提示词应详细描述画面内容、运镜方式、环境氛围
                - 【台词】音频默认开启（generateAudio=true），但模型只会按提示词里写明的台词发声。镜头有台词时，prompt 必须写入「对白：角色名：台词原文」，逐字保留；只写"说台词""开口说话"而不给台词文本，生成结果会只有动作与环境音，人物不会说话
                - 镜头无台词时不要臆造对白
                - 【分镜生成必读】为分镜镜头生成视频时，必须传入 storyboardItemId，并使用同步等待（waitForCompletion=true 或省略）：每个子 Agent 只处理一个镜头，父 Agent 并行派发多个子 Agent，同步等待不会串行，且能拿到真实生成结果（videoUrl/失败原因），最终报告才准确
                - 仅在用户明确要求「先提交不等结果」时才传 waitForCompletion=false：任务提交后立即返回，系统后台并行生成并自动挂载，但此时拿不到真实结果
                - 提供 firstFrameImageUrl 可大幅提升画面一致性
                - 提供 referenceImageUrls 可锁定角色形象、道具外观等（Seedance 2.0 多模态参考特性）
                - 传入 storyboardItemId 时，系统会按「角色 → 道具 → 场景」顺序自动补充该镜头关联的资产图作为参考图，无需你逐个查询资产再手动传 referenceImageUrls
                - 【重要】仅当未传 firstFrameImageUrl（文生视频）时才自动注入；传了首帧（图生视频）时系统不注入，因为首帧已承载画面信息，且当前模型首帧与参考图模式互斥，硬塞参考图会导致首帧被丢弃
                - 【复刻模式】模型支持参考视频时，系统会用项目原片的本镜头片段（参考视频+原声+首帧截图）做多模态参考复刻动作/运镜/音色；此模式下你传的首帧会被忽略（素材互斥）。返回结果里 replicateMode=true 即表示走了复刻
                - 【复刻分镜】复刻工作台生成的分镜条目自带原片片段与生成时长，duration 由系统按分镜时长自动设定，无需你手动指定；生成时务必传 storyboardItemId
                - 提示词里直接用主体名描述（如"男主""木质书桌""教室"）即可，系统会按真实注入顺序把首次出现的主体名回填为「男主（图片2）」，并在提示词末尾附加【参考图对应关系】；不要自己猜「图片N」编号
                - 角色真人照片不会自动注入（规避人脸合规限制），需要角色一致性时请提醒用户在资产侧上传彩铅手绘等风格化锚定图，并设为「锚定图」用途
                - 提供 referenceVideoUrls 可参考视频的动作、运镜、特效等
                - 提供 referenceAudioUrls 可参考音色、音乐旋律、对话内容等
                - 使用多模态参考时，提示词中用`图片1`/`视频1`/`音频1`等指代对应的参考素材
                - 同步等待模式下生成耗时较长（通常 1-5 分钟），请耐心等待
                - 如果你打算传首帧、尾帧、参考图、参考视频或参考音频，或不确定当前默认模型是否支持这些字段，请先调用 get_generation_model_capabilities
                %s

                %s
                """.formatted(modeHint, capabilityText);
    }

    @Override
    public String getParametersSchema() {
            AiModel model = resolvePreferredModelOrNull();
            GenerationModelCapabilityService.VideoModelCapability capability = model != null
                ? generationModelCapabilityService.resolveVideoCapability(model)
                : null;

            boolean exclusive = capability != null && capability.exclusiveInputModes();
            String exclusiveWarnFrame = exclusive
                ? "。⚠️ 当前模型与多模态参考模式互斥，传了首帧/尾帧就不要传 referenceImageUrls/referenceVideoUrls/referenceAudioUrls"
                : "";
            String exclusiveWarnRef = exclusive
                ? "。⚠️ 当前模型与首帧/首尾帧模式互斥，传了参考图/视频/音频就不要传 firstFrameImageUrl/lastFrameImageUrl"
                : "";

            String firstFrameDescription = capability != null && !capability.supportsFirstFrame()
                ? "当前默认模型不支持 firstFrameImageUrl，请不要传该字段"
                : "首帧参考图片URL（图生视频模式，强烈建议提供）" + exclusiveWarnFrame;
            String lastFrameDescription = capability != null && !capability.supportsLastFrame()
                ? "当前默认模型不支持 lastFrameImageUrl，请不要传该字段"
                : "尾帧参考图片URL（可选）" + exclusiveWarnFrame;
            String referenceImageDescription = capability != null && !capability.supportsReferenceImages()
                ? "当前默认模型不支持 referenceImageUrls，请不要传该字段"
                : "多模态参考图片URL列表，用于锁定角色形象、道具外观、场景参考等" + exclusiveWarnRef;
            String referenceVideoDescription = capability != null && !capability.supportsReferenceVideos()
                ? "当前默认模型不支持 referenceVideoUrls，请不要传该字段"
                : "参考视频URL列表，用于参考动作表现、运镜方式、特效风格等" + exclusiveWarnRef;
            String referenceAudioDescription = capability != null && !capability.supportsReferenceAudios()
                ? "当前默认模型不支持 referenceAudioUrls，请不要传该字段"
                : "参考音频URL列表，用于参考音色、音乐旋律、对话内容等" + exclusiveWarnRef;

            String durationDesc = "视频时长（秒）";
            if (capability != null && capability.defaultDuration() != null) {
                durationDesc += "，默认 " + capability.defaultDuration();
            }
            if (capability != null && capability.minDuration() != null && capability.maxDuration() != null) {
                durationDesc += "，范围 " + capability.minDuration() + "-" + capability.maxDuration() + " 秒";
            }

            String ratioDesc = "画面比例";
            if (capability != null && !capability.supportedAspectRatios().isEmpty()) {
                ratioDesc += "，支持：" + String.join("、", capability.supportedAspectRatios());
            } else {
                ratioDesc += "，如 16:9、9:16、1:1（默认 16:9）";
            }

            return JSONUtil.createObj()
                .set("type", "object")
                .set("properties", JSONUtil.createObj()
                    .set("prompt", JSONUtil.createObj()
                        .set("type", "string")
                        .set("description", "视频生成提示词，描述画面内容和运镜方式"))
                    .set("firstFrameImageUrl", JSONUtil.createObj()
                        .set("type", "string")
                        .set("description", firstFrameDescription))
                    .set("lastFrameImageUrl", JSONUtil.createObj()
                        .set("type", "string")
                        .set("description", lastFrameDescription))
                    .set("referenceImageUrls", JSONUtil.createObj()
                        .set("type", "array")
                        .set("items", JSONUtil.createObj().set("type", "string"))
                        .set("description", referenceImageDescription))
                    .set("referenceVideoUrls", JSONUtil.createObj()
                        .set("type", "array")
                        .set("items", JSONUtil.createObj().set("type", "string"))
                        .set("description", referenceVideoDescription))
                    .set("referenceAudioUrls", JSONUtil.createObj()
                        .set("type", "array")
                        .set("items", JSONUtil.createObj().set("type", "string"))
                        .set("description", referenceAudioDescription))
                    .set("ratio", JSONUtil.createObj()
                        .set("type", "string")
                        .set("description", ratioDesc))
                    .set("duration", JSONUtil.createObj()
                        .set("type", "integer")
                        .set("description", durationDesc))
                    .set("cameraFixed", JSONUtil.createObj()
                        .set("type", "boolean")
                        .set("description", "是否固定镜头（不做运动），默认 false"))
                    .set("storyboardItemId", JSONUtil.createObj()
                        .set("type", "integer")
                        .set("description", "分镜条目ID。传入后生成完成时系统自动把视频挂载到该条目；未传首帧时还会按「角色→道具→场景」自动带入该镜头的资产参考图，无需再调用 update_storyboard_item_video"))
                    .set("waitForCompletion", JSONUtil.createObj()
                        .set("type", "boolean")
                        .set("description", "是否同步等待生成完成（默认 true，推荐）：返回真实生成结果（videoUrl 或失败原因）。仅当用户明确要「只提交稍后看」时传 false：立即返回已提交，拿不到真实结果")))
                .set("required", JSONUtil.parseArray("[\"prompt\"]"))
                .toString();
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public String execute(String toolInput, ToolExecutionContext context) {
        try {
            JSONObject params = JSONUtil.parseObj(toolInput);
            String prompt = params.getStr("prompt");
            if (StrUtil.isBlank(prompt)) {
                return errorResult("缺少 prompt");
            }

            String firstFrameImageUrl = params.getStr("firstFrameImageUrl");
            String lastFrameImageUrl = params.getStr("lastFrameImageUrl");
            String ratio = params.getStr("ratio", "16:9");
            Integer duration = params.getInt("duration");
            Boolean cameraFixed = params.getBool("cameraFixed", false);
            Long storyboardItemId = params.getLong("storyboardItemId");
            boolean waitForCompletion = params.getBool("waitForCompletion", true);

            // 解析多模态参考图片列表
            List<String> referenceImageUrlList = new ArrayList<>();
            cn.hutool.json.JSONArray refImagesArr = params.getJSONArray("referenceImageUrls");
            if (refImagesArr != null) {
                for (int i = 0; i < refImagesArr.size(); i++) {
                    String url = refImagesArr.getStr(i);
                    if (StrUtil.isNotBlank(url)) {
                        referenceImageUrlList.add(url);
                    }
                }
            }
            String referenceImageUrls = CollUtil.isEmpty(referenceImageUrlList)
                    ? null : JSONUtil.toJsonStr(referenceImageUrlList);

            // 解析参考视频列表
            String referenceVideoUrls = parseUrlArray(params, "referenceVideoUrls");

            // 解析参考音频列表
            String referenceAudioUrls = parseUrlArray(params, "referenceAudioUrls");

            // 确定生成模式
            String generateMode = StrUtil.isNotBlank(firstFrameImageUrl) ? "image2video" : "text2video";

            AiModel model = resolvePreferredModel();

            // 分镜挂载：校验条目归属，任务带上业务挂载目标（生成完成后消费者自动回填）
            StoryboardItem storyboardItem = null;
            if (storyboardItemId != null) {
                accessGuard.requireStoryboardItem(storyboardItemId, context.getUserId());
                try {
                    storyboardItem = storyboardService.getItemById(storyboardItemId);
                } catch (Exception e) {
                    log.warn("[generate_video] 分镜条目读取失败，跳过资产注入与台词兜底: itemId={}, error={}",
                            storyboardItemId, e.getMessage());
                }
            }

            // 复刻分镜的时长由生成单元决定（单段最长 30 秒），必须与参考片段一致；
            // Agent 自行传的 duration 不作数，否则会截短原片片段对应的成片。
            Integer replicaDuration = resolveReplicaDuration(storyboardItem);
            if (replicaDuration != null) {
                duration = replicaDuration;
            } else if (duration == null || duration <= 0) {
                duration = 5;
            }

            // 复刻模式：优先用原片镜头片段（参考视频/音频/首帧截图）做多模态参考，
            // 复刻动作、运镜、节奏与音色。仅当模型声明支持参考视频时启用，否则自动回退。
            ReplicateInputs replicate = resolveReplicateInputs(storyboardItem, model, referenceVideoUrls);
            if (replicate.enabled()) {
                // 素材互斥：走多模态参考模式就必须放弃首尾帧，否则 normalize 会切模式并写入矛盾的提示
                if (StrUtil.isNotBlank(firstFrameImageUrl) || StrUtil.isNotBlank(lastFrameImageUrl)) {
                    log.info("[generate_video] 复刻模式优先，已忽略首/尾帧: itemId={}, first={}, last={}",
                            storyboardItemId, StrUtil.isNotBlank(firstFrameImageUrl),
                            StrUtil.isNotBlank(lastFrameImageUrl));
                    firstFrameImageUrl = null;
                    lastFrameImageUrl = null;
                }
                // 注意：原片首帧不插到第 1 位——Agent 可能已把「项目风格图」放在第 1 位并在
                // 提示词里写了「仅参考图片1的画面风格」，插队会顶掉它导致指代错位。
                // 因此首帧与资产图一律追加在末尾，真实编号由 appendReplicateHint 动态写入。
                referenceVideoUrls = JSONUtil.toJsonStr(List.of(replicate.videoUrl()));
                referenceAudioUrls = StrUtil.isBlank(replicate.audioUrl())
                        ? null : JSONUtil.toJsonStr(List.of(replicate.audioUrl()));
            }

            // 首帧可能刚被复刻模式清掉，生成模式要跟着重算（否则会以 image2video 提交但没有首帧）
            generateMode = StrUtil.isNotBlank(firstFrameImageUrl) ? "image2video" : "text2video";

            // 分镜关联资产自动注入：读取该镜头关联的角色/场景/道具资产图，补充到多模态参考图
            List<InjectedAsset> injectedAssets = List.of();
            if (storyboardItem != null) {
                try {
                    injectedAssets = injectStoryboardAssets(storyboardItem, referenceImageUrlList, model,
                            StrUtil.isNotBlank(firstFrameImageUrl));
                    if (!injectedAssets.isEmpty()) {
                        referenceImageUrls = JSONUtil.toJsonStr(referenceImageUrlList);
                    }
                } catch (Exception e) {
                    log.warn("[generate_video] 分镜关联资产注入失败（不影响生成）: itemId={}, error={}",
                            storyboardItemId, e.getMessage());
                }
            }
            if (replicate.enabled() || !injectedAssets.isEmpty()) {
                // 复刻模式下把原片首帧截图追加到末尾（构图/主体锚点），需守住模型的参考图上限
                if (replicate.enabled() && StrUtil.isNotBlank(replicate.frameUrl())
                        && !referenceImageUrlList.contains(replicate.frameUrl())) {
                    int limit = referenceImageLimit(model);
                    if (limit <= 0 || referenceImageUrlList.size() < limit) {
                        referenceImageUrlList.add(replicate.frameUrl());
                    } else {
                        log.info("[generate_video] 参考图已达上限 {} 张，跳过原片首帧: itemId={}",
                                limit, storyboardItemId);
                    }
                }
                referenceImageUrls = CollUtil.isEmpty(referenceImageUrlList)
                        ? null : JSONUtil.toJsonStr(referenceImageUrlList);
            }

            // 归属补全：分镜挂载的任务补 projectId（分镜条目只有 storyboardId，需经分镜主表取）。
            // 不补的话 afv_video_task.project_id 为 NULL，任务中心/生成任务列表按项目过滤时查不到这些任务。
            Long taskProjectId = null;
            if (storyboardItem != null && storyboardItem.getStoryboardId() != null) {
                try {
                    Storyboard storyboard = storyboardService.getById(storyboardItem.getStoryboardId());
                    if (storyboard != null) {
                        taskProjectId = storyboard.getProjectId();
                    }
                } catch (Exception e) {
                    log.warn("[generate_video] 分镜主表读取失败，任务缺少 projectId: itemId={}, error={}",
                            storyboardItemId, e.getMessage());
                }
            }

            // 构建生视频任务
            VideoTask task = VideoTask.builder()
                    .prompt(prompt)
                    .generateMode(generateMode)
                    .firstFrameImageUrl(firstFrameImageUrl)
                    .lastFrameImageUrl(lastFrameImageUrl)
                    .referenceImageUrls(referenceImageUrls)
                    .referenceVideoUrls(referenceVideoUrls)
                    .referenceAudioUrls(referenceAudioUrls)
                    .ratio(ratio)
                    .duration(duration)
                    .cameraFixed(cameraFixed)
                    // 显式开音频：队列入口 applyTaskDefaults 也会默认 true，这里写出来避免后续改动误关
                    .generateAudio(true)
                        .modelId(model.getId())
                    .count(1)
                    .userId(context.getUserId())
                    .projectId(taskProjectId)
                    .bizOwnerType(storyboardItemId != null ? "storyboard_item" : null)
                    .bizOwnerId(storyboardItemId)
                    .build();

            // 自动规范化：处理互斥模式、移除不支持的输入等
            generationModelCapabilityService.normalizeVideoTask(model, task);

            // 规范化后确认注入的参考图仍在，才补充「图片N 对应哪个资产」的指代说明
            appendAssetReferenceHint(task, injectedAssets);

            // 台词兜底：分镜有台词但提示词漏写时补入，避免「模型只看到说台词、没有台词正文」导致不发声
            appendMissingDialogue(task, storyboardItem);

            // 复刻素材语义：必须在主体绑定之后追加，否则提示词里已出现「图片N」会让绑定逻辑整体跳过
            appendReplicateHint(task, replicate);

            generationModelCapabilityService.validateVideoTask(model, task);

                    log.info("[generate_video] 提交生视频任务: prompt={}, mode={}, ratio={}, duration={}s, modelId={}, modelCode={}, 首帧: {}, 参考图: {}张(其中分镜资产自动注入{}张), 复刻: {}(参考视频={}, 参考音频={}), 挂载条目: {}, 同步等待: {}",
                        StrUtil.sub(prompt, 0, 80), generateMode, ratio, duration, model.getId(), model.getCode(),
                    firstFrameImageUrl != null ? "有" : "无",
                    referenceImageUrlList.size(),
                    injectedAssets.size(),
                    replicate.enabled() ? "开启" : "关闭",
                    task.getReferenceVideoUrls() != null ? "有" : "无",
                    task.getReferenceAudioUrls() != null ? "有" : "无",
                    storyboardItemId, waitForCompletion);

            // 异步模式：提交即返回，由消费者并行生成并自动挂载到分镜条目
            if (!waitForCompletion) {
                String taskId = videoGenerationConsumer.submitTask(task);
                // 落库用最终提示词（含系统补充的参考图指代说明），便于复现
                savePromptToStoryboardItem(storyboardItemId, task.getPrompt());
                return JSONUtil.createObj()
                        .set("status", "submitted")
                        .set("videoTaskId", taskId)
                        .set("storyboardItemId", storyboardItemId)
                        .set("replicateMode", replicate.enabled())
                        .set("message", storyboardItemId != null
                                ? "生成任务已提交到队列，系统将并行生成，完成后自动挂载到分镜条目，无需再调用 update_storyboard_item_video"
                                : "生成任务已提交到队列，稍后可在生成任务列表查看结果")
                        .toString();
            }

            // 提交到队列并同步等待结果
            VideoTask completed = videoGenerationConsumer.submitAndWait(task, WAIT_TIMEOUT_MS);

            // 从完成的任务中获取生成的视频 URL
            List<VideoItem> items = videoGenerationService.listItems(completed.getId());
            VideoItem videoItem = items.stream()
                    .filter(item -> StrUtil.isNotBlank(item.getVideoUrl()))
                    .findFirst()
                    .orElse(null);

            if (videoItem == null) {
                return errorResult("生成完成但未获取到视频 URL");
            }

            log.info("[generate_video] 生成成功: videoUrl={}, coverUrl={}",
                    videoItem.getVideoUrl(), videoItem.getCoverUrl());

            return JSONUtil.createObj()
                    .set("status", "success")
                    .set("videoUrl", videoItem.getVideoUrl())
                    .set("coverUrl", videoItem.getCoverUrl())
                    .set("duration", videoItem.getDuration())
                    .set("replicateMode", replicate.enabled())
                    .set("prompt", task.getPrompt())
                    .toString();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return errorResult("生成任务被中断");
        } catch (Exception e) {
            log.error("[generate_video] 生成视频失败", e);
            return errorResult("生成失败: " + e.getMessage());
        }
    }

    /**
     * 自动注入的参考图记录
     *
     * @param index       在最终 referenceImageUrls 中的序号（1 起）
     * @param imageUrl    图片URL
     * @param label       可读标签，如 角色「小林」（锚定/手绘图）
     * @param subjectName 主体名（资产名），用于在提示词里做「主体名 → 图片N」绑定
     */
    private record InjectedAsset(int index, String imageUrl, String label, String subjectName) {
    }

    /**
     * 从分镜条目关联的角色/场景/道具资产中解析参考图并追加到 {@code target}。
     * <p>
     * 规则：
     * <ul>
     *   <li>占用模型的 maxReferenceImages 配额，已有的（Agent 显式传入的）参考图优先保留</li>
     *   <li>互斥输入模型（Seedance 2.0）下，只要指定了首帧（I2V）就不注入，避免首帧被参考图模式顶掉</li>
     *   <li>角色默认不注入真人脸，仅注入打了 anchor/风格化标记的子资产</li>
     * </ul>
     */
    private List<InjectedAsset> injectStoryboardAssets(StoryboardItem storyboardItem,
                                                       List<String> target,
                                                       AiModel model,
                                                       boolean hasFirstFrame) {
        List<InjectedAsset> injected = new ArrayList<>();
        if (storyboardItem == null) {
            return injected;
        }
        GenerationModelCapabilityService.VideoModelCapability capability =
                generationModelCapabilityService.resolveVideoCapability(model);
        if (capability != null && !capability.supportsReferenceImages()) {
            return injected;
        }
        // 互斥模型（如 Seedance 2.0）：有首帧即视为 I2V 模式，资产视觉信息已由首帧承载。
        // 此时若再注入参考图，normalizeVideoTask 会在「参考图 >= 2 张」时切到多模态参考模式并丢弃首帧，
        // 用户精心生成的首帧会被顶掉 —— 因此有首帧时一律不注入资产参考图。
        if (capability != null && capability.exclusiveInputModes() && hasFirstFrame) {
            log.info("[generate_video] 互斥模型下已指定首帧（I2V 模式），不注入分镜资产参考图: itemId={}",
                    storyboardItem.getId());
            return injected;
        }

        int limit = capability != null && capability.maxReferenceImages() != null
                ? capability.maxReferenceImages() : 9;
        if (limit <= 0) {
            return injected;
        }

        List<StoryboardReferenceAssetResolver.ReferencedAsset> assets =
                referenceAssetResolver.resolveForStoryboardItem(storyboardItem);
        if (assets.isEmpty()) {
            return injected;
        }

        for (StoryboardReferenceAssetResolver.ReferencedAsset asset : assets) {
            if (target.size() >= limit) {
                log.info("[generate_video] 参考图已达模型上限 {} 张，剩余分镜资产未注入: itemId={}",
                        limit, storyboardItem.getId());
                break;
            }
            if (target.contains(asset.imageUrl())) {
                continue;
            }
            target.add(asset.imageUrl());
            injected.add(new InjectedAsset(target.size(), asset.imageUrl(), asset.label(), asset.assetName()));
        }

        if (!injected.isEmpty()) {
            log.info("[generate_video] 分镜资产自动注入参考图 {} 张: itemId={}, 明细={}",
                    injected.size(), storyboardItem.getId(),
                    injected.stream().map(a -> "图片" + a.index() + "=" + a.label()).toList());
        }
        return injected;
    }

    /**
     * 规范化后做两件事（仅当注入的参考图仍全部存在于任务里）：
     * <ol>
     *   <li>主体绑定：把提示词中首次出现的主体名标注成「主体名（图片N）」，编号来自真实注入结果，
     *       避免 Agent 自己编号与实际素材顺序对不上（串图）；若 Agent 已自行写了「图片N」则不介入。</li>
     *   <li>追加【参考图对应关系】表，作为模型对齐主体与素材的权威依据。</li>
     * </ol>
     */
    private void appendAssetReferenceHint(VideoTask task, List<InjectedAsset> injected) {
        if (task == null || injected.isEmpty()) {
            return;
        }
        String refs = task.getReferenceImageUrls();
        if (StrUtil.isBlank(refs)) {
            return;
        }
        for (InjectedAsset asset : injected) {
            if (!refs.contains(asset.imageUrl())) {
                // 规范化阶段丢弃了参考图（如切回首尾帧模式），此时不应再加指代说明
                log.info("[generate_video] 注入的参考图已被模型能力规范化移除，跳过指代说明: {}", asset.label());
                return;
            }
        }

        String original = task.getPrompt();
        String annotated = SubjectImageBinder.bind(original,
                injected.stream()
                        .map(a -> new SubjectImageBinder.Binding(a.subjectName(), a.index()))
                        .toList());
        if (!annotated.equals(original)) {
            task.setPrompt(annotated);
            log.info("[generate_video] 已在提示词中回填主体→参考图编号绑定: {}",
                    injected.stream().map(a -> a.subjectName() + "→图片" + a.index()).toList());
        }

        StringBuilder sb = new StringBuilder("\n\n【参考图对应关系】");
        for (InjectedAsset asset : injected) {
            sb.append("\n图片").append(asset.index()).append("：").append(asset.label());
        }
        task.setPrompt(task.getPrompt() + sb);
    }

    /**
     * 台词兜底：分镜条目的 dialogue 里有台词，但提示词正文找不到时，把漏写的台词补到提示词末尾。
     * <p>
     * 台词唯一的载体是提示词正文——只写「说台词」模型拿不到要说的内容，生成出来只有动作和环境音。
     * 判定口径与完整性检查器一致（去标点后子串包含），支持「角色A：台词1；角色B：台词2」多句写法。
     */
    private void appendMissingDialogue(VideoTask task, StoryboardItem storyboardItem) {
        if (task == null || storyboardItem == null) {
            return;
        }
        String dialogue = storyboardItem.getDialogue();
        if (StrUtil.isBlank(dialogue)) {
            return;
        }
        List<DialogueTextSupport.Line> missing = DialogueTextSupport.missingFrom(task.getPrompt(), dialogue);
        if (missing.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder("\n\n对白：");
        for (DialogueTextSupport.Line line : missing) {
            sb.append("\n").append(line.text());
        }
        task.setPrompt(task.getPrompt() + sb);
        log.warn("[generate_video] 提示词漏写台词，已自动补入 {} 句: itemId={}, 明细={}",
                missing.size(), storyboardItem.getId(),
                missing.stream().map(DialogueTextSupport.Line::text).toList());
    }

    /**
     * 复刻素材输入
     *
     * @param enabled  是否走多模态参考复刻模式
     * @param videoUrl 原片本镜头片段
     * @param audioUrl 原片本镜头原声（模型不支持参考音频时为 null）
     * @param frameUrl 原片本镜头首帧截图（作为参考图1，补足构图与主体信息）
     */
    private record ReplicateInputs(boolean enabled, String videoUrl, String audioUrl, String frameUrl) {

        static ReplicateInputs none() {
            return new ReplicateInputs(false, null, null, null);
        }
    }

    /** 复刻镜头按分镜时长生成；普通分镜不受影响（返回 null 时仍用默认 5 秒）。 */
    private Integer resolveReplicaDuration(StoryboardItem storyboardItem) {
        if (storyboardItem == null || StrUtil.isBlank(storyboardItem.getCustomData())) {
            return null;
        }
        try {
            JSONObject custom = JSONUtil.parseObj(storyboardItem.getCustomData());
            if (custom.getLong("replicaId") == null) {
                return null;
            }
            BigDecimal itemDuration = storyboardItem.getDuration();
            if (itemDuration == null || itemDuration.signum() <= 0) {
                return null;
            }
            return itemDuration.setScale(0, RoundingMode.CEILING).intValue();
        } catch (Exception e) {
            log.debug("[generate_video] 解析复刻时长失败: itemId={}, error={}",
                    storyboardItem.getId(), e.getMessage());
            return null;
        }
    }

    /**
     * 判断本镜头能否走复刻模式，并准备素材。
     * <p>
     * 依次校验：开关 → 分镜条目存在 → Agent 未显式指定参考视频 → 模型支持参考视频 → 素材可用。
     * 任一不满足即返回 {@code none()}，由调用方回退到首帧/文本模式。
     */
    private ReplicateInputs resolveReplicateInputs(StoryboardItem storyboardItem,
                                                   AiModel model,
                                                   String agentReferenceVideoUrls) {
        if (storyboardItem == null || !"prefer".equalsIgnoreCase(StrUtil.trimToEmpty(replicateMode))) {
            return ReplicateInputs.none();
        }
        if (StrUtil.isNotBlank(agentReferenceVideoUrls)) {
            // Agent 显式传了参考视频：尊重其选择，避免与原片切片叠加超出 maxReferenceVideos
            log.info("[generate_video] Agent 已显式指定参考视频，跳过原片复刻素材: itemId={}", storyboardItem.getId());
            return ReplicateInputs.none();
        }
        GenerationModelCapabilityService.VideoModelCapability capability =
                generationModelCapabilityService.resolveVideoCapability(model);
        if (capability == null || !capability.supportsReferenceVideos()) {
            // 非火山系等不支持参考视频的链路（openai/agnes/newapi），自动回退，不做无效注入
            log.debug("[generate_video] 当前模型不支持参考视频，跳过复刻模式: modelId={}", model.getId());
            return ReplicateInputs.none();
        }
        try {
            StoryboardShotMaterialService.ShotMaterial material =
                    shotMaterialService.prepareForGeneration(storyboardItem);
            if (material == null || StrUtil.isBlank(material.videoUrl())) {
                log.info("[generate_video] 镜头无可用原片片段，回退首帧/文本模式: itemId={}, 原因={}",
                        storyboardItem.getId(), material == null ? "无素材" : material.message());
                return ReplicateInputs.none();
            }
            String audioUrl = capability.supportsReferenceAudios() ? material.audioUrl() : null;
            return new ReplicateInputs(true, material.videoUrl(), audioUrl, material.firstFrameUrl());
        } catch (Exception e) {
            log.warn("[generate_video] 复刻素材准备失败，回退首帧/文本模式: itemId={}, error={}",
                    storyboardItem.getId(), e.getMessage());
            return ReplicateInputs.none();
        }
    }

    /**
     * 追加复刻素材语义说明，把「图片1/视频1/音频1」各自代表什么讲清楚，
     * 让模型知道要去对齐原片的构图、动作运镜与音色语气。
     */
    private void appendReplicateHint(VideoTask task, ReplicateInputs replicate) {
        if (task == null || replicate == null || !replicate.enabled()) {
            return;
        }
        if (StrUtil.isBlank(task.getReferenceVideoUrls())
                || !task.getReferenceVideoUrls().contains(replicate.videoUrl())) {
            // 被模型能力规范化移除（理论上已被前置判断挡住，这里兜底）
            log.info("[generate_video] 参考视频已被规范化移除，跳过复刻素材说明");
            return;
        }
        StringBuilder sb = new StringBuilder("\n\n【参考素材】本镜头按原片复刻，请严格对齐素材中的动作、运镜与声音：");
        if (StrUtil.isNotBlank(replicate.frameUrl()) && StrUtil.isNotBlank(task.getReferenceImageUrls())) {
            int frameIndex = indexOfUrl(task.getReferenceImageUrls(), replicate.frameUrl());
            if (frameIndex >= 0) {
                sb.append("\n图片").append(frameIndex + 1).append("：原片本镜头首帧（构图、主体与光影参考）");
            }
        }
        sb.append("\n视频1：原片本镜头片段（动作、运镜、节奏与转场参考）");
        if (StrUtil.isNotBlank(task.getReferenceAudioUrls())) {
            sb.append("\n音频1：原片本镜头原声（音色、语速与台词语气参考）");
        }
        task.setPrompt(task.getPrompt() + sb);
    }

    /** 模型的参考图数量上限；未声明时按 9 处理，返回 <=0 表示不限。 */
    private int referenceImageLimit(AiModel model) {
        GenerationModelCapabilityService.VideoModelCapability capability =
                generationModelCapabilityService.resolveVideoCapability(model);
        if (capability != null && capability.maxReferenceImages() != null) {
            return capability.maxReferenceImages();
        }
        return 9;
    }

    /** 在 JSON 数组字符串中查找 URL 的下标，找不到返回 -1。 */
    private int indexOfUrl(String urlsJson, String url) {
        if (StrUtil.isBlank(urlsJson) || StrUtil.isBlank(url)) {
            return -1;
        }
        try {
            cn.hutool.json.JSONArray arr = JSONUtil.parseArray(urlsJson);
            for (int i = 0; i < arr.size(); i++) {
                if (url.equals(arr.getStr(i))) {
                    return i;
                }
            }
        } catch (Exception ignored) {
            // 解析失败视为未找到
        }
        return -1;
    }

    /**
     * 异步提交时立即把视频提示词落到分镜条目（视频 URL 由消费者完成后自动回填）
     */
    private void savePromptToStoryboardItem(Long storyboardItemId, String prompt) {
        if (storyboardItemId == null || StrUtil.isBlank(prompt)) {
            return;
        }
        try {
            StoryboardItem item = storyboardService.getItemById(storyboardItemId);
            if (item == null) {
                log.warn("[generate_video] 挂载条目不存在，跳过提示词回填: itemId={}", storyboardItemId);
                return;
            }
            item.setVideoPrompt(prompt);
            storyboardService.updateItem(item);
        } catch (Exception e) {
            log.warn("[generate_video] 提示词回填分镜条目失败（不影响生成）: itemId={}, error={}",
                    storyboardItemId, e.getMessage());
        }
    }

    private AiModel resolvePreferredModel() {
        AiModel defaultModel = aiModelService.getDefaultByType(MODEL_TYPE_VIDEO);
        if (defaultModel != null) {
            return defaultModel;
        }
        List<AiModel> videoModels = aiModelService.getListByType(MODEL_TYPE_VIDEO);
        if (!videoModels.isEmpty()) {
            return videoModels.get(0);
        }
        throw new IllegalStateException("未配置可用的视频生成模型");
    }

    private AiModel resolvePreferredModelOrNull() {
        try {
            return resolvePreferredModel();
        } catch (Exception ignored) {
            return null;
        }
    }

    private String describeCurrentModelCapability() {
        AiModel model = resolvePreferredModelOrNull();
        return generationModelCapabilityService.describeVideoCapability(model);
    }

    private String errorResult(String message) {
        return JSONUtil.createObj().set("status", "error").set("message", message).toString();
    }

    /**
     * 从参数中解析 URL 数组字段，返回 JSON 字符串或 null
     */
    private String parseUrlArray(JSONObject params, String fieldName) {
        cn.hutool.json.JSONArray arr = params.getJSONArray(fieldName);
        if (arr == null || arr.isEmpty()) {
            return null;
        }
        List<String> urls = new ArrayList<>();
        for (int i = 0; i < arr.size(); i++) {
            String url = arr.getStr(i);
            if (StrUtil.isNotBlank(url)) {
                urls.add(url);
            }
        }
        return CollUtil.isEmpty(urls) ? null : JSONUtil.toJsonStr(urls);
    }
}
