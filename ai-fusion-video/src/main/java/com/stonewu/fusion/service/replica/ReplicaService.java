package com.stonewu.fusion.service.replica;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.ai.AiModel;
import com.stonewu.fusion.entity.asset.Asset;
import com.stonewu.fusion.entity.asset.AssetItem;
import com.stonewu.fusion.entity.generation.VideoItem;
import com.stonewu.fusion.entity.generation.VideoTask;
import com.stonewu.fusion.entity.project.Project;
import com.stonewu.fusion.entity.replica.ReplicaBlueprint;
import com.stonewu.fusion.entity.replica.ReplicaElement;
import com.stonewu.fusion.entity.replica.ReplicaJob;
import com.stonewu.fusion.entity.storyboard.Storyboard;
import com.stonewu.fusion.entity.storyboard.StoryboardEpisode;
import com.stonewu.fusion.entity.storyboard.StoryboardItem;
import com.stonewu.fusion.entity.storyboard.StoryboardScene;
import com.stonewu.fusion.mapper.asset.AssetItemMapper;
import com.stonewu.fusion.mapper.asset.AssetMapper;
import com.stonewu.fusion.mapper.replica.ReplicaBlueprintMapper;
import com.stonewu.fusion.mapper.replica.ReplicaElementMapper;
import com.stonewu.fusion.mapper.replica.ReplicaJobMapper;
import com.stonewu.fusion.service.ai.AiModelService;
import com.stonewu.fusion.service.asset.AssetService;
import com.stonewu.fusion.service.generation.GenerationModelCapabilityService;
import com.stonewu.fusion.service.generation.video.VideoFrameExtractor;
import com.stonewu.fusion.service.generation.video.VideoGenerationService;
import com.stonewu.fusion.service.generation.video.consumer.VideoGenerationConsumer;
import com.stonewu.fusion.service.project.ProjectService;
import com.stonewu.fusion.service.replica.ReplicaGroupService;
import com.stonewu.fusion.service.project.dto.ProjectWorkspaceOverview;
import com.stonewu.fusion.service.replica.ReplicaDtos.AdaptRequest;
import com.stonewu.fusion.service.replica.ReplicaDtos.Beat;
import com.stonewu.fusion.service.replica.ReplicaDtos.ChatStreamEvent;
import com.stonewu.fusion.service.replica.ReplicaDtos.BindElementRequest;
import com.stonewu.fusion.service.replica.ReplicaDtos.Blueprint;
import com.stonewu.fusion.service.replica.ReplicaDtos.BlueprintVersion;
import com.stonewu.fusion.service.replica.ReplicaDtos.ChatMessage;
import com.stonewu.fusion.service.replica.ReplicaDtos.CreateJobRequest;
import com.stonewu.fusion.service.replica.ReplicaDtos.Dialogue;
import com.stonewu.fusion.service.replica.ReplicaDtos.ElementView;
import com.stonewu.fusion.service.replica.ReplicaDtos.GenerateResult;
import com.stonewu.fusion.service.replica.ReplicaDtos.GeneratedSegment;
import com.stonewu.fusion.service.replica.ReplicaDtos.Generation;
import com.stonewu.fusion.service.replica.ReplicaDtos.GenerationUnit;
import com.stonewu.fusion.service.replica.ReplicaDtos.JobDetail;
import com.stonewu.fusion.service.replica.ReplicaDtos.JobSummary;
import com.stonewu.fusion.service.replica.ReplicaDtos.MaterializeResult;
import com.stonewu.fusion.service.replica.ReplicaDtos.Meta;
import com.stonewu.fusion.service.replica.ReplicaDtos.Node;
import com.stonewu.fusion.service.replica.ReplicaDtos.ProgressStream;
import com.stonewu.fusion.service.replica.ReplicaDtos.SaveConversationRequest;
import com.stonewu.fusion.service.replica.ReplicaDtos.TextRewrite;
import com.stonewu.fusion.service.storage.StorageAccessUrlService;
import com.stonewu.fusion.service.storyboard.StoryboardService;
import com.stonewu.fusion.service.storyboard.VideoComposeService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** 复刻工作台：解析、要素绑定、改编、物化成项目分镜。 */
@Service
@Slf4j
public class ReplicaService {

    private static final String STATUS_DRAFT = "draft";
    private static final String STATUS_PARSING = "parsing";
    private static final String STATUS_PARSED = "parsed";
    private static final String STATUS_ADAPTING = "adapting";
    private static final String STATUS_READY = "ready";
    /** 新剧本草稿已生成、等待用户确认采纳。 */
    private static final String STATUS_DRAFT_READY = "draft_ready";
    private static final String STATUS_MATERIALIZING = "materializing";
    private static final String STATUS_MATERIALIZED = "materialized";
    private static final String STATUS_GENERATING = "generating";
    private static final String STATUS_GENERATED = "generated";
    private static final String STATUS_FAILED = "failed";
    private static final String STAGE_ORIGINAL = "original";
    private static final String STAGE_ADAPTED = "adapted";
    /** 待确认的新剧本草稿（采纳后才会覆盖为 adapted）。 */
    private static final String STAGE_DRAFT = "draft";
    /** 视频生成模型类型。 */
    private static final int MODEL_TYPE_VIDEO = 3;
    /** 复刻分镜单段参考视频上限，与 Seedance 2.5 单次直出一致。 */
    private static final int MAX_GENERATION_SECONDS = 30;
    /** 生成提示词尾部统一追加的基础质感约束（复刻链路通用，来自带货提示词方法论）。 */
    private static final String BASE_QUALITY_SUFFIX = "电影质感，画面丝滑无卡顿，细节丰富，锐度清晰，色彩自然还原，主体结构正常比例自然";
    private static final Duration VIDEO_URL_TTL = Duration.ofHours(2);
    private static final ObjectMapper JSON = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private final ReplicaJobMapper jobMapper;
    private final ReplicaBlueprintMapper blueprintMapper;
    private final ReplicaElementMapper elementMapper;
    private final ReplicaAnalysisService analysisService;
    private final ProjectService projectService;
    private final ReplicaGroupService replicaGroupService;
    private final StoryboardService storyboardService;
    private final StorageAccessUrlService storageAccessUrlService;
    private final AssetMapper assetMapper;
    private final AssetItemMapper assetItemMapper;
    private final AssetService assetService;
    private final AiModelService aiModelService;
    private final GenerationModelCapabilityService generationModelCapabilityService;
    private final VideoGenerationService videoGenerationService;
    private final VideoGenerationConsumer videoGenerationConsumer;
    private final VideoComposeService videoComposeService;
    private final VideoFrameExtractor videoFrameExtractor;
    private final Executor executor;

    /** 解析中每个任务的最新剧本流式预览（preview + 已识别镜头数），供进度 SSE 合并下发。 */
    private final Map<Long, ProgressStream> liveProgress = new ConcurrentHashMap<>();

    public ReplicaService(ReplicaJobMapper jobMapper,
                          ReplicaBlueprintMapper blueprintMapper,
                          ReplicaElementMapper elementMapper,
                          ReplicaAnalysisService analysisService,
                          ProjectService projectService,
                          ReplicaGroupService replicaGroupService,
                          StoryboardService storyboardService,
                          StorageAccessUrlService storageAccessUrlService,
                          AssetMapper assetMapper,
                          AssetItemMapper assetItemMapper,
                          AssetService assetService,
                          AiModelService aiModelService,
                          GenerationModelCapabilityService generationModelCapabilityService,
                          VideoGenerationService videoGenerationService,
                          VideoGenerationConsumer videoGenerationConsumer,
                          VideoComposeService videoComposeService,
                          VideoFrameExtractor videoFrameExtractor,
                          @Qualifier("storyboardTaskExecutor") Executor executor) {
        this.jobMapper = jobMapper;
        this.blueprintMapper = blueprintMapper;
        this.elementMapper = elementMapper;
        this.analysisService = analysisService;
        this.projectService = projectService;
        this.replicaGroupService = replicaGroupService;
        this.storyboardService = storyboardService;
        this.storageAccessUrlService = storageAccessUrlService;
        this.assetMapper = assetMapper;
        this.assetItemMapper = assetItemMapper;
        this.assetService = assetService;
        this.aiModelService = aiModelService;
        this.generationModelCapabilityService = generationModelCapabilityService;
        this.videoGenerationService = videoGenerationService;
        this.videoGenerationConsumer = videoGenerationConsumer;
        this.videoComposeService = videoComposeService;
        this.videoFrameExtractor = videoFrameExtractor;
        this.executor = executor;
    }

    public JobSummary create(CreateJobRequest request, Long userId) {
        if (request == null || StrUtil.isBlank(request.getSourceVideoUrl())) {
            throw new BusinessException(400, "请先上传参考视频");
        }
        if (request.getModelId() == null) {
            throw new BusinessException(400, "请选择用于解析的模型");
        }
        if (request.getGroupId() != null
                && !replicaGroupService.canAccessGroup(request.getGroupId(), userId)) {
            throw new BusinessException(403, "分组不存在或无权访问");
        }
        ReplicaJob job = ReplicaJob.builder()
                .userId(userId)
                .groupId(request.getGroupId())
                .modelId(request.getModelId())
                .sourceVideoUrl(truncate(request.getSourceVideoUrl().trim(), 2048))
                .sourceVideoName(truncate(request.getSourceVideoName(), 512))
                .sourceVideoSize(request.getSourceVideoSize())
                .projectName(truncate(request.getProjectName(), 255))
                .category(truncate(request.getCategory(), 64))
                .platform(truncate(request.getPlatform(), 64))
                .extraRequirement(truncate(request.getExtraRequirement(), 1024))
                .projectType(truncate(request.getProjectType(), 64))
                .aspectRatio(truncate(request.getAspectRatio(), 32))
                .artStyle(truncate(request.getArtStyle(), 128))
                .status(STATUS_DRAFT)
                .stage("等待解析")
                .progress(0)
                .build();
        jobMapper.insert(job);
        return toSummary(job);
    }

    public List<JobSummary> list(Long userId) {
        return jobMapper.selectList(new LambdaQueryWrapper<ReplicaJob>()
                        .eq(ReplicaJob::getUserId, userId)
                        .orderByDesc(ReplicaJob::getCreateTime))
                .stream().map(this::toSummary).collect(Collectors.toList());
    }

    /** 重命名复刻任务，列表页内联编辑用。 */
    public JobSummary rename(Long replicaId, String projectName, Long userId) {
        ReplicaJob job = requireAccessible(replicaId, userId);
        String name = StrUtil.trimToNull(projectName);
        if (name == null) {
            throw new BusinessException(400, "任务名不能为空");
        }
        jobMapper.update(null, new LambdaUpdateWrapper<ReplicaJob>()
                .eq(ReplicaJob::getId, replicaId)
                .set(ReplicaJob::getProjectName, truncate(name, 255)));
        job.setProjectName(truncate(name, 255));
        return toSummary(job);
    }

    /** 把复刻任务移动到分组；groupId 为 null 表示移出到「未分组」。 */
    public JobSummary moveToGroup(Long replicaId, Long groupId, Long userId) {
        ReplicaJob job = requireAccessible(replicaId, userId);
        if (groupId != null && !replicaGroupService.canAccessGroup(groupId, userId)) {
            throw new BusinessException(403, "分组不存在或无权访问");
        }
        jobMapper.update(null, new LambdaUpdateWrapper<ReplicaJob>()
                .eq(ReplicaJob::getId, replicaId)
                .set(ReplicaJob::getGroupId, groupId));
        job.setGroupId(groupId);
        return toSummary(job);
    }

    /** 逻辑删除复刻任务（处理中禁止删除，避免异步任务回写已删除记录）。 */
    public void delete(Long replicaId, Long userId) {
        ReplicaJob job = requireAccessible(replicaId, userId);
        if (isBusy(job)) {
            throw new BusinessException(409, "任务正在处理中，请稍后再删除");
        }
        jobMapper.deleteById(replicaId);
        log.info("[Replica] 复刻任务已删除: replicaId={}", replicaId);
    }

    /**
     * 服务重启后回收孤儿「处理中」任务：异步/SSE 线程会随 JVM 退出而丢失，
     * 但数据库里的 status 仍停在占用态（parsing/adapting/materializing/generating），
     * 若不回收，任务会永久卡在「处理中」导致无法删除或重试。启动时统一重置为失败。
     */
    public void recoverInterruptedJobs() {
        List<ReplicaJob> busy = jobMapper.selectList(new LambdaQueryWrapper<ReplicaJob>()
                .in(ReplicaJob::getStatus, STATUS_PARSING, STATUS_ADAPTING,
                        STATUS_MATERIALIZING, STATUS_GENERATING));
        if (busy.isEmpty()) {
            return;
        }
        for (ReplicaJob job : busy) {
            String previousStatus = job.getStatus();
            jobMapper.update(null, new LambdaUpdateWrapper<ReplicaJob>()
                    .eq(ReplicaJob::getId, job.getId())
                    .set(ReplicaJob::getStatus, STATUS_FAILED)
                    .set(ReplicaJob::getStage, "任务已中断")
                    .set(ReplicaJob::getErrorMessage, "服务重启导致任务中断，请重新操作"));
            log.warn("[Replica] 回收孤儿处理中任务: replicaId={}, previousStatus={}",
                    job.getId(), previousStatus);
        }
    }

    public JobDetail detail(Long id, Long userId) {
        ReplicaJob job = requireAccessible(id, userId);
        List<ReplicaBlueprint> blueprints = blueprintMapper.selectList(
                new LambdaQueryWrapper<ReplicaBlueprint>()
                        .eq(ReplicaBlueprint::getReplicaId, id)
                        .orderByAsc(ReplicaBlueprint::getVersion));
        ReplicaBlueprint original = null;
        ReplicaBlueprint adapted = null;
        ReplicaBlueprint draft = null;
        for (ReplicaBlueprint blueprint : blueprints) {
            if (STAGE_ORIGINAL.equals(blueprint.getStage())) {
                original = blueprint;
            } else if (STAGE_ADAPTED.equals(blueprint.getStage())) {
                adapted = blueprint;
            } else if (STAGE_DRAFT.equals(blueprint.getStage())) {
                draft = blueprint;
            }
        }
        List<ReplicaElement> elements = elementMapper.selectList(
                new LambdaQueryWrapper<ReplicaElement>()
                        .eq(ReplicaElement::getReplicaId, id)
                        .orderByAsc(ReplicaElement::getType)
                        .orderByAsc(ReplicaElement::getId));
        // 重新解析会产出新 original 版本；旧 adapted 的结构已经过期，不能再展示/物化
        if (original != null && adapted != null
                && !Objects.equals(adapted.getParentVersion(), original.getVersion())) {
            adapted = null;
        }
        // 要素绑定在 adapted 之后又被改过时，旧新剧本不再对应当前资产，隐藏并提示重新生成
        if (adapted != null && !Objects.equals(adapted.getChecksum(), bindingSignature(elements))) {
            adapted = null;
        }
        // 草稿同理：重新解析或绑定变更后，旧草稿失效，隐藏并提示重新生成
        if (draft != null) {
            if (original == null || !Objects.equals(draft.getParentVersion(), original.getVersion())) {
                draft = null;
            } else if (!Objects.equals(draft.getChecksum(), bindingSignature(elements))) {
                draft = null;
            }
        }
        List<BlueprintVersion> versions = blueprints.stream()
                .map(b -> BlueprintVersion.builder()
                        .id(b.getId()).version(b.getVersion()).stage(b.getStage())
                        .summary(b.getSummary()).totalDurationSec(b.getTotalDurationSec())
                        .nodeCount(b.getNodeCount()).createTime(b.getCreateTime()).build())
                .collect(Collectors.toList());
        String videoUrl = job.getSourceVideoUrl();
        try {
            String accessible = storageAccessUrlService.toAccessibleUrl(
                    job.getSourceVideoUrl(), VIDEO_URL_TTL);
            if (StrUtil.isNotBlank(accessible)) {
                videoUrl = accessible;
            }
        } catch (Exception e) {
            log.warn("[Replica] 参考视频签名失败，返回原始地址: replicaId={}, reason={}", id, e.getMessage());
        }
        Blueprint originalParsed = parseBlueprint(original);
        Blueprint draftParsed = parseBlueprint(draft);
        return JobDetail.builder()
                .job(toSummary(job))
                .videoUrl(videoUrl)
                .originalBlueprint(originalParsed)
                .adaptedBlueprint(parseBlueprint(adapted))
                .draftBlueprint(draftParsed)
                .draftSummary(draftParsed == null ? null
                        : buildDiffSummary(originalParsed, draftParsed, elements))
                .elements(elements.stream().map(this::toView).collect(Collectors.toList()))
                .versions(versions)
                .conversation(parseConversation(job.getConversationJson()))
                .build();
    }

    /** 覆盖保存整段对话，刷新页面后据此恢复聊天记录。 */
    public List<ChatMessage> saveConversation(Long replicaId, SaveConversationRequest request, Long userId) {
        requireAccessible(replicaId, userId);
        List<ChatMessage> messages = request == null ? List.of() : request.getMessages();
        List<ChatMessage> safe = messages == null ? new ArrayList<>()
                : messages.stream()
                        .filter(Objects::nonNull)
                        .filter(m -> StrUtil.isNotBlank(m.getText()))
                        .map(m -> ChatMessage.builder()
                                .role(StrUtil.blankToDefault(m.getRole(), "system"))
                                .text(truncate(m.getText(), 4096))
                                .at(StrUtil.blankToDefault(m.getAt(), ""))
                                .tone(m.getTone())
                                .thinking(StrUtil.isBlank(m.getThinking()) ? null
                                        : truncate(m.getThinking(), 4096))
                                .images(m.getImages() == null ? null
                                        : m.getImages().stream().filter(StrUtil::isNotBlank)
                                                .map(String::trim).collect(Collectors.toList()))
                                .build())
                        .collect(Collectors.toList());
        if (safe.size() > 500) {
            safe = safe.subList(safe.size() - 500, safe.size());
        }
        String json;
        try {
            json = JSON.writeValueAsString(safe);
        } catch (IOException e) {
            throw new BusinessException(500, "序列化对话失败: " + e.getMessage());
        }
        jobMapper.update(null, new LambdaUpdateWrapper<ReplicaJob>()
                .eq(ReplicaJob::getId, replicaId)
                .set(ReplicaJob::getConversationJson, json));
        return safe;
    }

    private List<ChatMessage> parseConversation(String conversationJson) {
        if (StrUtil.isBlank(conversationJson)) {
            return List.of();
        }
        try {
            return JSON.readValue(conversationJson,
                    JSON.getTypeFactory().constructCollectionType(List.class, ChatMessage.class));
        } catch (IOException e) {
            log.warn("[Replica] 对话消息解析失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 服务端追加一轮对话（用户消息 + 助手回复），刷新页面后据此恢复聊天记录。
     * 改写结果落库时同步写入，保证对话与服务端 authoritative 状态一致。
     */
    private void appendConversationTurn(ReplicaJob job, String userText, String assistantText,
                                        List<String> imageUrls, String assistantThinking) {
        List<ChatMessage> messages = new ArrayList<>(parseConversation(job.getConversationJson()));
        String now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm"));
        List<String> images = imageUrls == null ? null : imageUrls.stream()
                .filter(StrUtil::isNotBlank)
                .map(String::trim)
                .collect(Collectors.toList());
        messages.add(ChatMessage.builder().role("user").text(truncate(userText, 4096))
                .at(now).images(images == null || images.isEmpty() ? null : images).build());
        messages.add(ChatMessage.builder().role("assistant").text(truncate(assistantText, 4096)).at(now)
                .thinking(StrUtil.isBlank(assistantThinking) ? null : truncate(assistantThinking, 4096)).build());
        if (messages.size() > 500) {
            messages = new ArrayList<>(messages.subList(messages.size() - 500, messages.size()));
        }
        String json;
        try {
            json = JSON.writeValueAsString(messages);
        } catch (IOException e) {
            throw new BusinessException(500, "序列化对话失败: " + e.getMessage());
        }
        job.setConversationJson(json);
        jobMapper.update(null, new LambdaUpdateWrapper<ReplicaJob>()
                .eq(ReplicaJob::getId, job.getId())
                .set(ReplicaJob::getConversationJson, json));
    }

    private JobSummary toSummary(ReplicaJob job) {
        return JobSummary.builder()
                .id(job.getId()).userId(job.getUserId()).groupId(job.getGroupId())
                .projectId(job.getProjectId()).modelId(job.getModelId())
                .sourceVideoUrl(job.getSourceVideoUrl()).sourceVideoName(job.getSourceVideoName())
                .sourceVideoSize(job.getSourceVideoSize()).sourceVideoDuration(job.getSourceVideoDuration())
                .sourceVideoCoverUrl(job.getSourceVideoCoverUrl())
                .projectName(job.getProjectName()).category(job.getCategory()).platform(job.getPlatform())
                .extraRequirement(job.getExtraRequirement()).projectType(job.getProjectType())
                .aspectRatio(job.getAspectRatio()).artStyle(job.getArtStyle())
                .status(job.getStatus()).stage(job.getStage()).progress(job.getProgress())
                .errorMessage(job.getErrorMessage()).currentBlueprintId(job.getCurrentBlueprintId())
                .resultVideoUrl(job.getResultVideoUrl()).resultCoverUrl(job.getResultCoverUrl())
                .generatedSegments(parseSegments(job.getGeneratedSegments()))
                .createTime(job.getCreateTime()).updateTime(job.getUpdateTime())
                .build();
    }

    private List<GeneratedSegment> parseSegments(String generatedSegmentsJson) {
        if (StrUtil.isBlank(generatedSegmentsJson)) {
            return null;
        }
        try {
            return JSON.readValue(generatedSegmentsJson,
                    JSON.getTypeFactory().constructCollectionType(List.class, GeneratedSegment.class));
        } catch (IOException e) {
            log.warn("[Replica] 段落结果解析失败: {}", e.getMessage());
            return null;
        }
    }

    private Blueprint parseBlueprint(ReplicaBlueprint entity) {
        if (entity == null || StrUtil.isBlank(entity.getStructureJson())) {
            return null;
        }
        try {
            return JSON.readValue(entity.getStructureJson(), Blueprint.class);
        } catch (IOException e) {
            log.warn("[Replica] 蓝图解析失败: blueprintId={}, reason={}", entity.getId(), e.getMessage());
            return null;
        }
    }

    private ElementView toView(ReplicaElement element) {
        List<Integer> occurrences = new ArrayList<>();
        if (StrUtil.isNotBlank(element.getOccurrencesJson())) {
            try {
                occurrences = JSON.readValue(element.getOccurrencesJson(),
                        JSON.getTypeFactory().constructCollectionType(List.class, Integer.class));
            } catch (IOException e) {
                log.warn("[Replica] 要素出现位置解析失败: elementId={}", element.getId());
            }
        }
        return ElementView.builder()
                .id(element.getId()).replicaId(element.getReplicaId())
                .blueprintId(element.getBlueprintId()).elementKey(element.getElementKey())
                .type(element.getType()).name(element.getName()).description(element.getDescription())
                .visualSpecJson(element.getVisualSpecJson()).importance(element.getImportance())
                .replaceRecommended(element.getReplaceRecommended()).occurrences(occurrences)
                .status(element.getStatus()).assetId(element.getAssetId())
                .assetItemId(element.getAssetItemId()).assetName(element.getAssetName())
                .assetCoverUrl(element.getAssetCoverUrl()).assetItemImageUrl(element.getAssetItemImageUrl())
                .bindingSource(element.getBindingSource()).bindingNote(element.getBindingNote())
                .build();
    }

    private ReplicaJob requireAccessible(Long id, Long userId) {
        ReplicaJob job = jobMapper.selectById(id);
        if (job == null || Boolean.TRUE.equals(job.getDeleted())) {
            throw new BusinessException(404, "复刻任务不存在");
        }
        if (userId != null && !Objects.equals(job.getUserId(), userId)) {
            throw new BusinessException(403, "无权访问该复刻任务");
        }
        return job;
    }

    /** 异步解析：接口立即返回，前端轮询 job 状态。 */
    public JobSummary parse(Long id, Long userId) {
        ReplicaJob job = requireAccessible(id, userId);
        if (STATUS_PARSING.equals(job.getStatus()) || STATUS_ADAPTING.equals(job.getStatus())
                || STATUS_MATERIALIZING.equals(job.getStatus())
                || STATUS_GENERATING.equals(job.getStatus())) {
            throw new BusinessException(409, "任务正在处理中，请稍后再试");
        }
        if (STATUS_MATERIALIZED.equals(job.getStatus()) && job.getProjectId() != null) {
            throw new BusinessException(409, "该复刻任务已生成项目，无法重新解析");
        }
        // 条件更新抢占任务：双击或两个标签页同时解析时只有一个能进入解析
        int claimed = jobMapper.update(null, new LambdaUpdateWrapper<ReplicaJob>()
                .eq(ReplicaJob::getId, id)
                .eq(ReplicaJob::getStatus, job.getStatus())
                .set(ReplicaJob::getStatus, STATUS_PARSING)
                .set(ReplicaJob::getStage, "准备解析")
                .set(ReplicaJob::getProgress, 1)
                .set(ReplicaJob::getErrorMessage, null));
        if (claimed == 0) {
            throw new BusinessException(409, "任务状态已变化，请刷新后重试");
        }
        job.setStatus(STATUS_PARSING);
        job.setStage("准备解析");
        job.setProgress(1);
        job.setErrorMessage(null);
        try {
            executor.execute(() -> doParse(job.getId()));
        } catch (RuntimeException e) {
            job.setStatus(STATUS_FAILED);
            job.setStage("任务提交失败");
            job.setErrorMessage(truncate(
                    StrUtil.blankToDefault(e.getMessage(), "解析线程池繁忙"), 2048));
            jobMapper.updateById(job);
            throw new BusinessException(503, "解析任务提交失败，请稍后重试");
        }
        return toSummary(job);
    }

    private void doParse(Long replicaId) {
        ReplicaJob job = jobMapper.selectById(replicaId);
        if (job == null) {
            return;
        }
        try {
            ReplicaAnalysisService.AnalysisResult result = analysisService.analyze(job, progress -> {
                job.setStage(progress.stage());
                job.setProgress(Math.max(1, Math.min(95, progress.percent())));
                jobMapper.updateById(job);
                // 把模型正在输出的剧本片段与已识别镜头数暂存，供进度 SSE 逐拍下发。
                // 模型进入「整理蓝图」等阶段会回传空预览，保留上一次非空片段避免卡片闪烁消失。
                String preview = progress.preview();
                Integer draftShots = progress.draftShots();
                if (preview == null) {
                    ProgressStream previous = liveProgress.get(replicaId);
                    if (previous != null) {
                        preview = previous.getPreview();
                        draftShots = previous.getDraftShots();
                    }
                }
                liveProgress.put(replicaId, ProgressStream.builder()
                        .status(STATUS_PARSING)
                        .stage(progress.stage())
                        .progress(job.getProgress())
                        .preview(preview)
                        .draftShots(draftShots)
                        .build());
            });
            attachNodeFrames(job, result.blueprint());
            ReplicaBlueprint original = saveBlueprint(job, STAGE_ORIGINAL, null, result);
            replaceElements(job, original, result.elements());
            job.setStatus(STATUS_PARSED);
            job.setStage("解析完成");
            job.setProgress(100);
            job.setCurrentBlueprintId(original.getId());
            job.setSourceVideoDuration(result.totalDurationSec());
            job.setErrorMessage(null);
            job.setGeneratedSegments(null);
            job.setResultVideoUrl(null);
            job.setResultCoverUrl(null);
            jobMapper.updateById(job);
            log.info("[Replica] 解析完成: replicaId={}, blueprintId={}, elements={}",
                    replicaId, original.getId(), result.elements().size());
        } catch (Exception e) {
            log.error("[Replica] 解析失败: replicaId={}", replicaId, e);
            job.setStatus(STATUS_FAILED);
            job.setStage("解析失败");
            job.setErrorMessage(truncate(
                    StrUtil.blankToDefault(e.getMessage(), e.getClass().getSimpleName()), 2048));
            jobMapper.updateById(job);
        } finally {
            // 解析结束，清掉流式预览，避免 SSE 在终态后仍返回过期的片段
            liveProgress.remove(replicaId);
        }
    }

    private ReplicaBlueprint saveBlueprint(ReplicaJob job, String stage, Integer parentVersion,
                                           ReplicaAnalysisService.AnalysisResult result) {
        int version = nextVersion(job.getId(), stage);
        String json;
        try {
            json = JSON.writeValueAsString(result.blueprint());
        } catch (IOException e) {
            throw new BusinessException(500, "序列化蓝图失败: " + e.getMessage());
        }
        ReplicaBlueprint blueprint = ReplicaBlueprint.builder()
                .replicaId(job.getId())
                .version(version)
                .stage(stage)
                .parentVersion(parentVersion)
                .summary(result.summary())
                .totalDurationSec(result.totalDurationSec())
                .nodeCount(result.blueprint().getNodes() == null ? 0 : result.blueprint().getNodes().size())
                .structureJson(json)
                .checksum(result.checksum())
                .createdBy(job.getUserId())
                .build();
        blueprintMapper.insert(blueprint);
        return blueprint;
    }

    private int nextVersion(Long replicaId, String stage) {
        ReplicaBlueprint latest = blueprintMapper.selectOne(new LambdaQueryWrapper<ReplicaBlueprint>()
                .eq(ReplicaBlueprint::getReplicaId, replicaId)
                .eq(ReplicaBlueprint::getStage, stage)
                .orderByDesc(ReplicaBlueprint::getVersion)
                .last("limit 1"));
        return latest == null || latest.getVersion() == null ? 1 : latest.getVersion() + 1;
    }

    private void replaceElements(ReplicaJob job, ReplicaBlueprint blueprint,
                                 List<ReplicaDtos.ElementDraft> drafts) {
        elementMapper.deletePhysicallyByReplicaId(job.getId());
        if (drafts == null) {
            return;
        }
        for (ReplicaDtos.ElementDraft draft : drafts) {
            String occurrences;
            try {
                occurrences = JSON.writeValueAsString(draft.getShotIndexes());
            } catch (IOException e) {
                occurrences = "[]";
            }
            ReplicaElement element = ReplicaElement.builder()
                    .replicaId(job.getId())
                    .blueprintId(blueprint.getId())
                    .elementKey(draft.getElementKey())
                    .type(draft.getType())
                    .name(draft.getName())
                    .description(draft.getDescription())
                    .importance(draft.getImportance())
                    .replaceRecommended(draft.getReplaceRecommended())
                    .occurrencesJson(occurrences)
                    .status("unbound")
                    .build();
            elementMapper.insert(element);
        }
    }

    @Transactional
    public ElementView bindElement(Long replicaId, Long elementId, BindElementRequest request, Long userId) {
        ReplicaJob job = requireAccessible(replicaId, userId);
        if (STATUS_PARSING.equals(job.getStatus()) || STATUS_ADAPTING.equals(job.getStatus())
                || STATUS_MATERIALIZING.equals(job.getStatus())
                || STATUS_GENERATING.equals(job.getStatus())) {
            throw new BusinessException(409, "任务正在处理中，请稍后再试");
        }
        if (STATUS_MATERIALIZED.equals(job.getStatus()) && job.getProjectId() != null) {
            throw new BusinessException(409, "该复刻任务已生成项目，无法再修改要素");
        }
        ReplicaElement element = elementMapper.selectById(elementId);
        if (element == null || !Objects.equals(element.getReplicaId(), job.getId())) {
            throw new BusinessException(404, "复刻要素不存在");
        }
        if (request == null) {
            throw new BusinessException(400, "绑定参数不能为空");
        }
        String status = StrUtil.blankToDefault(request.getStatus(), "bound");
        if (!"bound".equals(status) && !"kept".equals(status) && !"unbound".equals(status)) {
            throw new BusinessException(400, "不支持的要素状态: " + status);
        }
        element.setStatus(status);
        element.setAssetId(request.getAssetId());
        element.setAssetItemId(request.getAssetItemId());
        element.setBindingNote(truncate(request.getBindingNote(), 512));
        element.setBindingSource("manual");
        boolean bound = "bound".equals(element.getStatus());
        // 保留原要素/解绑时清掉旧资产快照，避免页面继续显示上一次的替换信息
        if (!bound) {
            element.setAssetId(null);
            element.setAssetItemId(null);
            element.setAssetName(null);
            element.setAssetCoverUrl(null);
            element.setAssetItemImageUrl(null);
        }
        if (StrUtil.isNotBlank(request.getName())) {
            element.setName(StrUtil.sub(request.getName().trim(), 0, 120));
        }
        if (StrUtil.isNotBlank(request.getDescription())) {
            element.setDescription(request.getDescription().trim());
        }
        if (bound && request.getAssetId() != null) {
            Asset asset = assetMapper.selectById(request.getAssetId());
            if (asset == null) {
                throw new BusinessException(404, "资产不存在");
            }
            if (!assetService.canAccessAsset(asset, userId)) {
                throw new BusinessException(403, "无权使用该资产");
            }
            element.setAssetName(asset.getName());
            element.setAssetCoverUrl(asset.getCoverUrl());
        }
        if (bound && request.getAssetItemId() != null) {
            AssetItem item = assetItemMapper.selectById(request.getAssetItemId());
            if (item == null) {
                throw new BusinessException(404, "资产条目不存在");
            }
            if (item.getAssetId() != null && !assetService.canAccessAsset(item.getAssetId(), userId)) {
                throw new BusinessException(403, "无权使用该资产");
            }
            if (element.getAssetId() != null && !Objects.equals(element.getAssetId(), item.getAssetId())) {
                throw new BusinessException(400, "资产条目与所选资产不匹配");
            }
            String itemImage = StrUtil.blankToDefault(item.getImageUrl(), item.getThumbnailUrl());
            if (StrUtil.isBlank(itemImage)) {
                throw new BusinessException(400, "该资产形象没有可用图片，请先上传形象图");
            }
            element.setAssetItemImageUrl(itemImage);
            if (StrUtil.isBlank(element.getAssetName())) {
                element.setAssetName(item.getName());
            }
            if (element.getAssetId() == null) {
                element.setAssetId(item.getAssetId());
            }
        }
        if (bound && element.getAssetItemId() == null) {
            // 生成链路只认子资产图片；仅绑定主资产无法提供参考图
            throw new BusinessException(400, "请选择具体的资产形象（图片）");
        }
        elementMapper.updateById(element);
        return toView(element);
    }

    /**
     * 按已绑定资产改写蓝图：镜头顺序、时长、景别、台词全部保持不变，
     * 只替换描述里的角色/场景/道具名称，并记录替换说明。
     */
    @Transactional
    public JobDetail adapt(Long replicaId, AdaptRequest request, Long userId) {
        return doGenerateDraft(replicaId, request, userId, null, true);
    }

    /**
     * 对话式 SSE 流：先判断用户是「闲聊/澄清」还是「要改剧本」，再走对应链路。
     * <ul>
     *   <li>闲聊/提问：轻量对话，只回话、不读蓝图、不落库，几秒内返回。</li>
     *   <li>改写：生成「新剧本草稿」（不覆盖正式蓝图），并把变更摘要与草稿推给前端，
     *       由用户点「采纳」后才正式应用。</li>
     * </ul>
     * 推理模型可能几十秒只思考、不吐正文；这里额外挂一个心跳，让前端在等待阶段
     * 也能看到「已等待 N 秒」的思考状态，避免误判为卡死。
     */
    public Flux<ServerSentEvent<ChatStreamEvent>> chatStream(Long replicaId, String instruction,
                                                             List<String> imageUrls, Long userId) {
        return Flux.defer(() -> Flux.<ServerSentEvent<ChatStreamEvent>>create(emitter -> {
            AdaptRequest request = AdaptRequest.builder()
                    .instruction(instruction)
                    .imageUrls(imageUrls)
                    .build();
            AtomicReference<String> thinkingTail = new AtomicReference<>("正在理解你的需求…");
            AtomicLong startedAt = new AtomicLong(System.currentTimeMillis());
            AtomicBoolean finished = new AtomicBoolean(false);
            AtomicBoolean replyStarted = new AtomicBoolean(false);
            ScheduledExecutorService heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "replica-chat-heartbeat");
                thread.setDaemon(true);
                return thread;
            });
            ScheduledFuture<?> heartbeat = heartbeatExecutor.scheduleAtFixedRate(() -> {
                if (finished.get() || replyStarted.get()) {
                    return;
                }
                long waited = (System.currentTimeMillis() - startedAt.get()) / 1000;
                String tail = StrUtil.blankToDefault(thinkingTail.get(), "正在理解你的需求…");
                emitter.next(ServerSentEvent.<ChatStreamEvent>builder()
                        .event("thinking")
                        .data(ChatStreamEvent.builder().type("thinking")
                                .delta(tail + "（已等待 " + waited + " 秒）").build())
                        .build());
            }, 4, 4, TimeUnit.SECONDS);
            try {
                // 先推一条「思考中」占位，确保前端一打开连接就进入机器人思考状态，
                // 模型真正的推理增量会在后续 thinking 事件里持续追加。
                emitter.next(ServerSentEvent.<ChatStreamEvent>builder()
                        .event("thinking")
                        .data(ChatStreamEvent.builder().type("thinking")
                                .delta("正在理解你的需求…").build())
                        .build());
                Consumer<ChatStreamEvent> sink = event -> {
                    if ("thinking".equals(event.getType()) && event.getDelta() != null) {
                        thinkingTail.set(event.getDelta());
                    } else if ("progress".equals(event.getType()) && event.getMessage() != null) {
                        // 工作过程也同步到心跳尾巴，等待阶段显示当前在做哪一步
                        thinkingTail.set(event.getMessage());
                    } else if ("reply".equals(event.getType())) {
                        replyStarted.set(true);
                    }
                    emitter.next(ServerSentEvent.<ChatStreamEvent>builder()
                            .event(event.getType()).data(event).build());
                };
                boolean rewrite = isRewriteIntent(replicaId, instruction, imageUrls, userId);
                if (rewrite) {
                    sink.accept(ChatStreamEvent.builder().type("progress")
                            .message("已识别为改写需求，开始生成新剧本草稿…").progress(10).build());
                    doGenerateDraft(replicaId, request, userId, sink, false);
                } else {
                    doChat(replicaId, request, userId, sink);
                }
                emitter.complete();
            } catch (BusinessException e) {
                emitter.next(ServerSentEvent.<ChatStreamEvent>builder()
                        .event("error")
                        .data(ChatStreamEvent.builder().type("error").message(e.getMessage()).build())
                        .build());
                emitter.complete();
            } catch (Exception e) {
                log.error("[Replica] 对话流式处理失败: replicaId={}", replicaId, e);
                emitter.next(ServerSentEvent.<ChatStreamEvent>builder()
                        .event("error")
                        .data(ChatStreamEvent.builder().type("error")
                                .message(StrUtil.blankToDefault(
                                        e.getMessage(), e.getClass().getSimpleName())).build())
                        .build());
                emitter.complete();
            } finally {
                finished.set(true);
                heartbeat.cancel(false);
                heartbeatExecutor.shutdownNow();
            }
        })).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 判断当前消息该走「改写」还是「闲聊」。
     * 只要带了替换参考图，就一定是改写；否则交给轻量分类模型判断。
     */
    private boolean isRewriteIntent(Long replicaId, String instruction, List<String> imageUrls, Long userId) {
        if (imageUrls != null && !imageUrls.isEmpty()) {
            return true;
        }
        if (StrUtil.isBlank(instruction)) {
            return false;
        }
        ReplicaJob job = requireAccessible(replicaId, userId);
        return "rewrite".equals(analysisService.classifyIntent(job, instruction));
    }

    /** 轻量对话：只回话/追问，不产出新蓝图、不改状态、不落蓝图，仅把当前剧本摘要注入上下文后追加对话记录。 */
    private void doChat(Long replicaId, AdaptRequest request, Long userId, Consumer<ChatStreamEvent> sink) {
        ReplicaJob job = requireAccessible(replicaId, userId);
        if (isBusy(job)) {
            throw new BusinessException(409, "任务正在处理中，请稍后再试");
        }
        if (STATUS_MATERIALIZED.equals(job.getStatus()) && job.getProjectId() != null) {
            throw new BusinessException(409, "该复刻任务已生成项目，请直接进入分镜页");
        }
        String userInstruction = request == null ? null : StrUtil.trimToNull(request.getInstruction());
        List<String> imageUrls = request == null ? null : request.getImageUrls();
        StringBuilder replyBuilder = new StringBuilder();
        StringBuilder thinkBuilder = new StringBuilder();
        sink.accept(ChatStreamEvent.builder().type("progress")
                .message("正在思考你的问题…").progress(30).build());
        String scriptContext = buildChatContext(replicaId);
        String reply = analysisService.chatStream(job, userInstruction, imageUrls, scriptContext,
                delta -> {
                    replyBuilder.append(delta);
                    sink.accept(ChatStreamEvent.builder().type("reply")
                            .delta(replyBuilder.toString()).build());
                },
                delta -> {
                    thinkBuilder.append(delta);
                    if (thinkBuilder.length() > 1200) {
                        thinkBuilder.delete(0, thinkBuilder.length() - 1200);
                    }
                    sink.accept(ChatStreamEvent.builder().type("thinking")
                            .delta(thinkBuilder.toString()).build());
                });
        if (StrUtil.isBlank(reply)) {
            reply = StrUtil.blankToDefault(replyBuilder.toString(), "收到，你可以告诉我："
                    + "换主角 / 换产品 / 换场景 / 改台词 / 改开头钩子 / 改语气，我来生成新剧本。");
        }
        appendConversationTurn(job, userInstruction, reply, imageUrls, thinkBuilder.toString());
        sink.accept(ChatStreamEvent.builder().type("done").detail(detail(replicaId, userId)).build());
    }

    /**
     * 把当前复刻剧本压成一段紧凑的纯文本摘要，作为聊天上下文交给模型，
     * 让它在回答「怎么改」时能引用真实的镜头/要素，而不是凭空臆测。
     * 优先取已改编的正式剧本，没有则退回原片剧本；都为空时返回 null（不注入上下文）。
     */
    private String buildChatContext(Long replicaId) {
        Blueprint original = parseBlueprint(latestBlueprint(replicaId, STAGE_ORIGINAL));
        Blueprint adapted = parseBlueprint(latestBlueprint(replicaId, STAGE_ADAPTED));
        Blueprint source = adapted != null ? adapted : original;
        if (source == null || source.getNodes() == null || source.getNodes().isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (source.getMeta() != null) {
            if (StrUtil.isNotBlank(source.getMeta().getTitle())) {
                sb.append("标题：").append(source.getMeta().getTitle()).append('\n');
            }
            if (StrUtil.isNotBlank(source.getMeta().getSummary())) {
                sb.append("概要：").append(source.getMeta().getSummary()).append('\n');
            }
        }
        if (source.getBeats() != null && !source.getBeats().isEmpty()) {
            sb.append("节拍：");
            sb.append(source.getBeats().stream()
                    .filter(b -> StrUtil.isNotBlank(b.getName()))
                    .map(b -> b.getName() + (StrUtil.isNotBlank(b.getSummary()) ? "（" + b.getSummary() + "）" : ""))
                    .collect(Collectors.joining("；")));
            sb.append('\n');
        }
        if (source.getNodes() != null) {
            sb.append("镜头：\n");
            for (Node node : source.getNodes()) {
                String summary = StrUtil.blankToDefault(node.getSummary(), "未填写画面描述");
                sb.append(node.getOrder()).append(". ")
                        .append("(").append(formatSec(node.getStartSec())).append("-")
                        .append(formatSec(node.getEndSec())).append(") ")
                        .append(StrUtil.nullToEmpty(node.getRole())).append(" ")
                        .append(truncate(summary, 60)).append('\n');
            }
        }
        List<ReplicaElement> elements = elementMapper.selectList(
                new LambdaQueryWrapper<ReplicaElement>().eq(ReplicaElement::getReplicaId, replicaId));
        if (elements != null && !elements.isEmpty()) {
            sb.append("可替换要素：");
            sb.append(elements.stream()
                    .map(e -> e.getElementKey() + "(" + elementTypeLabel(e.getType()) + "/" + e.getName() + ")")
                    .collect(Collectors.joining("；")));
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String elementTypeLabel(String type) {
        if ("character".equals(type)) return "角色";
        if ("scene".equals(type)) return "场景";
        if ("prop".equals(type)) return "道具";
        return StrUtil.blankToDefault(type, "要素");
    }

    private static String formatSec(BigDecimal value) {
        if (value == null) return "--";
        return value.stripTrailingZeros().toPlainString() + "s";
    }

    private JobDetail doGenerateDraft(Long replicaId, AdaptRequest request, Long userId,
                                      Consumer<ChatStreamEvent> sink, boolean commit) {
        ReplicaJob job = requireAccessible(replicaId, userId);
        if (STATUS_PARSING.equals(job.getStatus()) || STATUS_ADAPTING.equals(job.getStatus())
                || STATUS_MATERIALIZING.equals(job.getStatus())
                || STATUS_GENERATING.equals(job.getStatus())) {
            throw new BusinessException(409, "任务正在处理中，请稍后再试");
        }
        if (STATUS_MATERIALIZED.equals(job.getStatus()) && job.getProjectId() != null) {
            throw new BusinessException(409, "该复刻任务已生成项目，请直接进入分镜页");
        }
        ReplicaBlueprint originalEntity = latestBlueprint(replicaId, STAGE_ORIGINAL);
        if (originalEntity == null) {
            throw new BusinessException(400, "请先解析参考视频");
        }
        Blueprint original = parseBlueprint(originalEntity);
        if (original == null || original.getNodes() == null) {
            throw new BusinessException(500, "原蓝图为空，无法改编");
        }
        List<ReplicaElement> elements = elementMapper.selectList(
                new LambdaQueryWrapper<ReplicaElement>().eq(ReplicaElement::getReplicaId, replicaId));
        // 以「原名 -> 替换名」建立映射，保证摘要、台词、提示词、生成单元都能同步替换
        Map<String, String> replacements = buildReplacements(elements);
        // 记录占用态之前的状态，生成中途失败时回滚，避免任务卡在「生成新剧本」导致无法删除/重试
        String previousStatus = job.getStatus();
        String previousStage = job.getStage();
        Integer previousProgress = job.getProgress();
        int claimed = jobMapper.update(null, new LambdaUpdateWrapper<ReplicaJob>()
                .eq(ReplicaJob::getId, replicaId)
                .eq(ReplicaJob::getStatus, job.getStatus())
                .set(ReplicaJob::getStatus, STATUS_ADAPTING)
                .set(ReplicaJob::getStage, "生成新剧本")
                .set(ReplicaJob::getProgress, 20));
        if (claimed == 0) {
            throw new BusinessException(409, "任务状态已变化，请刷新后重试");
        }
        job.setStatus(STATUS_ADAPTING);
        job.setStage("生成新剧本");
        job.setProgress(20);

        if (sink != null) {
            sink.accept(ChatStreamEvent.builder().type("progress")
                    .message("正在分析原片结构与替换要素…").progress(20).build());
        }

        Blueprint adapted;
        try {
            adapted = JSON.readValue(JSON.writeValueAsString(original), Blueprint.class);
        } catch (IOException e) {
            throw new BusinessException(500, "复制蓝图失败: " + e.getMessage());
        }
        // 语义改写：用户给了补充要求时，让模型按指令改写文字（只改文字、不动结构）。
        // 失败或无结果时自动退回下方机械替换，保证流程不中断；机械替换随后仍会兜底要素名映射。
        // 模型同时产出对话式回复（豆包式），用于在侧边对话里向用户确认改动 + 追问下一步。
        // 用户上传的替换参考图一并交给模型，模型据此更准确地理解「换成什么」。
        // SSE 路径下把模型的思考与回复逐字透出，形成「思考中 → 打字输出」的对话体验。
        String assistantReply = null;
        String assistantThinking = null;
        String userInstruction = request != null ? StrUtil.trimToNull(request.getInstruction()) : null;
        List<String> imageUrls = request != null ? request.getImageUrls() : null;
        if (userInstruction != null) {
            TextRewrite rewrite = null;
            if (sink != null) {
                sink.accept(ChatStreamEvent.builder().type("progress")
                        .message("正在理解改写要求并逐字生成…").progress(40).build());
                StringBuilder thinkingTail = new StringBuilder();
                rewrite = analysisService.rewriteAdaptedTextStreaming(
                        job, adapted, replacements, userInstruction, imageUrls,
                        replyPreview -> sink.accept(ChatStreamEvent.builder()
                                .type("reply").delta(replyPreview).build()),
                        thinkingChunk -> {
                            thinkingTail.append(thinkingChunk);
                            if (thinkingTail.length() > 1200) {
                                thinkingTail.delete(0, thinkingTail.length() - 1200);
                            }
                            sink.accept(ChatStreamEvent.builder()
                                    .type("thinking").delta(thinkingTail.toString()).build());
                        });
                assistantThinking = thinkingTail.toString();
            } else {
                rewrite = analysisService.rewriteAdaptedText(
                        job, adapted, replacements, userInstruction, imageUrls);
            }
            if (rewrite != null) {
                applyTextRewrite(adapted, rewrite);
                assistantReply = rewrite.getReply();
                log.info("[Replica] 模型语义改写已应用: replicaId={}", replicaId);
            } else {
                log.info("[Replica] 模型语义改写不可用，退回机械替换: replicaId={}", replicaId);
            }
        }
        for (Node node : adapted.getNodes()) {
            node.setRole(replaceNames(node.getRole(), replacements));
            node.setSummary(replaceNames(node.getSummary(), replacements));
            if (node.getGeneration() != null) {
                node.getGeneration().setVideoPrompt(
                        replaceNames(node.getGeneration().getVideoPrompt(), replacements));
            }
            if (node.getDialogue() != null) {
                for (Dialogue line : node.getDialogue()) {
                    line.setSpeaker(replaceNames(line.getSpeaker(), replacements));
                    line.setText(replaceNames(line.getText(), replacements));
                }
            }
        }
        if (adapted.getBeats() != null) {
            for (ReplicaDtos.Beat beat : adapted.getBeats()) {
                beat.setName(replaceNames(beat.getName(), replacements));
                beat.setSummary(replaceNames(beat.getSummary(), replacements));
            }
        }
        if (adapted.getMeta() != null) {
            adapted.getMeta().setTitle(replaceNames(adapted.getMeta().getTitle(), replacements));
            adapted.getMeta().setSummary(replaceNames(adapted.getMeta().getSummary(), replacements));
            adapted.getMeta().setAdaptationNotes(buildAdaptationNotes(elements, request));
        }
        if (adapted.getGenerationPlan() != null) {
            if (adapted.getGenerationPlan().getUnits() != null) {
                for (GenerationUnit unit : adapted.getGenerationPlan().getUnits()) {
                    unit.setSummary(replaceNames(unit.getSummary(), replacements));
                    String unitPrompt = replaceNames(unit.getVideoPrompt(), replacements);
                    String hint = buildReplacementHint(unit, elements);
                    unit.setVideoPrompt(StrUtil.isBlank(hint)
                            ? unitPrompt : StrUtil.nullToEmpty(unitPrompt) + hint);
                }
            }
            if (request != null && request.getModelId() != null) {
                adapted.getGenerationPlan().setModelId(request.getModelId());
            }
        }
        if (sink != null) {
            sink.accept(ChatStreamEvent.builder().type("progress")
                    .message("正在整理新剧本草稿…").progress(85).build());
        }
        ReplicaAnalysisService.AnalysisResult result = new ReplicaAnalysisService.AnalysisResult(
                adapted, List.of(),
                adapted.getMeta() == null ? originalEntity.getTotalDurationSec()
                        : adapted.getMeta().getTotalDurationSec(),
                adapted.getMeta() == null ? originalEntity.getSummary() : adapted.getMeta().getSummary(),
                // adapted/draft 的 checksum 记录生成本版时的要素绑定快照，用于识别后续绑定变更
                bindingSignature(elements));
        String stage = commit ? STAGE_ADAPTED : STAGE_DRAFT;
        ReplicaBlueprint saved;
        try {
            if (!commit) {
                deleteDrafts(replicaId);
            }
            saved = saveBlueprint(job, stage, originalEntity.getVersion(), result);
            job.setErrorMessage(null);
            job.setGeneratedSegments(null);
            job.setResultVideoUrl(null);
            job.setResultCoverUrl(null);
            if (commit) {
                job.setStatus(STATUS_READY);
                job.setStage("新剧本已生成");
                job.setCurrentBlueprintId(saved.getId());
            } else {
                // 草稿不覆盖正式蓝图、也不推进 currentBlueprintId，等用户「采纳」才生效
                job.setStatus(STATUS_DRAFT_READY);
                job.setStage("新剧本待确认");
            }
            job.setProgress(100);
            jobMapper.updateById(job);
        } catch (RuntimeException e) {
            // 落库/更新中途失败：把任务状态回滚到占用前，避免卡在「生成新剧本」导致无法删除或重试
            log.warn("[Replica] 生成新剧本落库失败，回滚任务状态: replicaId={}, previousStatus={}, reason={}",
                    replicaId, previousStatus, e.getMessage());
            jobMapper.update(null, new LambdaUpdateWrapper<ReplicaJob>()
                    .eq(ReplicaJob::getId, replicaId)
                    .set(ReplicaJob::getStatus, previousStatus)
                    .set(ReplicaJob::getStage, previousStage)
                    .set(ReplicaJob::getProgress, previousProgress == null ? 0 : previousProgress)
                    .set(ReplicaJob::getErrorMessage, StrUtil.maxLength(
                            StrUtil.blankToDefault(e.getMessage(), e.getClass().getSimpleName()), 2048)));
            throw e;
        }
        if (userInstruction != null) {
            appendConversationTurn(job, userInstruction, StrUtil.blankToDefault(assistantReply,
                    commit ? "已按你的描述更新剧本，你可以继续补充细节，或点「生成视频」。"
                            : "新剧本草稿已生成，请确认改动；满意后点「采纳」，也可继续修改。"), imageUrls,
                    assistantThinking);
        }
        log.info("[Replica] {}完成: replicaId={}, blueprintId={}, nodes={}, replacements={}",
                commit ? "改编" : "草稿生成", replicaId, saved.getId(), adapted.getNodes().size(),
                replacements.size());
        JobDetail resultDetail = detail(replicaId, userId);
        if (sink != null) {
            if (!commit) {
                sink.accept(ChatStreamEvent.builder().type("draft")
                        .draft(adapted)
                        .summary(buildDiffSummary(original, adapted, elements))
                        .build());
            }
            sink.accept(ChatStreamEvent.builder().type("done").detail(resultDetail).build());
        }
        return resultDetail;
    }

    /** 物理删除该任务的旧草稿，保证同一时刻最多只有一版待确认草稿。
     * 草稿是临时产物，逻辑删除会占住唯一索引 (replica_id, stage, version)，改用物理删除。 */
    private void deleteDrafts(Long replicaId) {
        blueprintMapper.deletePhysicallyByStage(replicaId, STAGE_DRAFT);
    }

    /** 采纳草稿：把待确认的新剧本草稿提升为正式 adapted 蓝图，并推进到可生成状态。 */
    @Transactional
    public JobDetail applyDraft(Long replicaId, Long userId) {
        ReplicaJob job = requireAccessible(replicaId, userId);
        if (isBusy(job)) {
            throw new BusinessException(409, "任务正在处理中，请稍后再试");
        }
        ReplicaBlueprint draft = latestBlueprint(replicaId, STAGE_DRAFT);
        if (draft == null) {
            throw new BusinessException(409, "没有待确认的新剧本草稿");
        }
        ReplicaBlueprint original = latestBlueprint(replicaId, STAGE_ORIGINAL);
        if (original == null || !Objects.equals(draft.getParentVersion(), original.getVersion())) {
            throw new BusinessException(409, "原片已重新解析，草稿已失效，请重新生成新剧本");
        }
        List<ReplicaElement> elements = elementMapper.selectList(
                new LambdaQueryWrapper<ReplicaElement>().eq(ReplicaElement::getReplicaId, replicaId));
        if (!Objects.equals(draft.getChecksum(), bindingSignature(elements))) {
            throw new BusinessException(409, "要素绑定已变更，请重新生成新剧本");
        }
        int adaptedVersion = nextVersion(replicaId, STAGE_ADAPTED);
        draft.setStage(STAGE_ADAPTED);
        draft.setVersion(adaptedVersion);
        blueprintMapper.updateById(draft);
        job.setStatus(STATUS_READY);
        job.setStage("新剧本已确认");
        job.setProgress(100);
        job.setCurrentBlueprintId(draft.getId());
        job.setErrorMessage(null);
        job.setGeneratedSegments(null);
        job.setResultVideoUrl(null);
        job.setResultCoverUrl(null);
        jobMapper.updateById(job);
        log.info("[Replica] 草稿已采纳: replicaId={}, blueprintId={}", replicaId, draft.getId());
        return detail(replicaId, userId);
    }

    /** 放弃草稿：删除待确认草稿，回退到上一个正式状态。 */
    @Transactional
    public JobDetail discardDraft(Long replicaId, Long userId) {
        ReplicaJob job = requireAccessible(replicaId, userId);
        if (isBusy(job)) {
            throw new BusinessException(409, "任务正在处理中，请稍后再试");
        }
        deleteDrafts(replicaId);
        ReplicaBlueprint adapted = latestBlueprint(replicaId, STAGE_ADAPTED);
        boolean hasCommitted = adapted != null;
        job.setStatus(hasCommitted ? STATUS_READY : STATUS_PARSED);
        job.setStage(hasCommitted ? "新剧本已生成" : "解析完成");
        jobMapper.updateById(job);
        log.info("[Replica] 草稿已放弃: replicaId={}", replicaId);
        return detail(replicaId, userId);
    }

    /** 从绑定要素里提取「原名 -> 替换名」映射。 */
    private static Map<String, String> buildReplacements(List<ReplicaElement> elements) {
        Map<String, String> replacements = new LinkedHashMap<>();
        if (elements == null) {
            return replacements;
        }
        for (ReplicaElement element : elements) {
            if (!"bound".equals(element.getStatus())
                    || StrUtil.isBlank(element.getName())
                    || StrUtil.isBlank(element.getAssetName())
                    || Objects.equals(element.getName(), element.getAssetName())) {
                continue;
            }
            replacements.put(element.getName(), element.getAssetName());
        }
        return replacements;
    }

    /** 生成草稿相对原片的人类可读变更摘要，供预览区快速判断改了什么。 */
    private static String buildDiffSummary(Blueprint original, Blueprint draft,
                                           List<ReplicaElement> elements) {
        if (original == null || draft == null) {
            return null;
        }
        List<String> lines = new ArrayList<>();
        Map<String, String> replacements = buildReplacements(elements);
        if (!replacements.isEmpty()) {
            lines.add("要素替换：" + replacements.entrySet().stream()
                    .map(e -> e.getKey() + " → " + e.getValue())
                    .collect(Collectors.joining("；")));
        }
        if (draft.getMeta() != null && original.getMeta() != null
                && StrUtil.isNotBlank(draft.getMeta().getTitle())
                && !Objects.equals(original.getMeta().getTitle(), draft.getMeta().getTitle())) {
            lines.add("标题改为：「" + draft.getMeta().getTitle() + "」");
        }
        if (draft.getNodes() == null || original.getNodes() == null) {
            return lines.isEmpty() ? null : String.join("\n", lines);
        }
        Map<String, Node> originalNodes = new LinkedHashMap<>();
        for (Node node : original.getNodes()) {
            if (StrUtil.isNotBlank(node.getNodeKey())) {
                originalNodes.put(node.getNodeKey(), node);
            }
        }
        int textChanged = 0;
        int dialogueChanged = 0;
        for (Node node : draft.getNodes()) {
            Node before = originalNodes.get(node.getNodeKey());
            if (before == null) {
                continue;
            }
            String beforePrompt = before.getGeneration() == null ? ""
                    : StrUtil.nullToEmpty(before.getGeneration().getVideoPrompt());
            String afterPrompt = node.getGeneration() == null ? ""
                    : StrUtil.nullToEmpty(node.getGeneration().getVideoPrompt());
            boolean textDiff = !Objects.equals(StrUtil.nullToEmpty(before.getSummary()),
                    StrUtil.nullToEmpty(node.getSummary()))
                    || !Objects.equals(beforePrompt, afterPrompt)
                    || !Objects.equals(before.getRole(), node.getRole());
            if (textDiff) {
                textChanged++;
            }
            if (!Objects.equals(dialogueText(before), dialogueText(node))) {
                dialogueChanged++;
            }
        }
        if (textChanged > 0) {
            lines.add("调整了 " + textChanged + " 个镜头的画面/文案");
        }
        if (dialogueChanged > 0) {
            lines.add("改动了 " + dialogueChanged + " 个镜头的台词");
        }
        return lines.isEmpty() ? "已生成新剧本草稿，请确认改动" : String.join("\n", lines);
    }

    private static String dialogueText(Node node) {
        if (node == null || node.getDialogue() == null || node.getDialogue().isEmpty()) {
            return "";
        }
        return node.getDialogue().stream()
                .map(line -> StrUtil.nullToEmpty(line.getSpeaker()) + ":" + StrUtil.nullToEmpty(line.getText()))
                .collect(Collectors.joining(";"));
    }

    /**
     * 当前已绑定要素的快照指纹。adapted 生成时写入 checksum，
     * 之后只要用户的绑定发生变化，旧新剧本就会被判定为过期。
     */
    private static String bindingSignature(List<ReplicaElement> elements) {
        StringBuilder payload = new StringBuilder();
        if (elements != null) {
            List<ReplicaElement> sorted = new ArrayList<>(elements);
            sorted.sort(Comparator.comparing(
                    (ReplicaElement element) -> StrUtil.nullToEmpty(element.getElementKey())));
            for (ReplicaElement element : sorted) {
                if (!"bound".equals(element.getStatus())) {
                    continue;
                }
                payload.append(StrUtil.nullToEmpty(element.getElementKey())).append('=')
                        .append(element.getAssetItemId()).append('|')
                        .append(StrUtil.nullToEmpty(element.getName())).append('|')
                        .append(StrUtil.nullToEmpty(element.getAssetName())).append(';');
            }
        }
        return sha256(payload.toString());
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private ReplicaBlueprint latestBlueprint(Long replicaId, String stage) {
        return blueprintMapper.selectOne(new LambdaQueryWrapper<ReplicaBlueprint>()
                .eq(ReplicaBlueprint::getReplicaId, replicaId)
                .eq(ReplicaBlueprint::getStage, stage)
                .orderByDesc(ReplicaBlueprint::getVersion)
                .last("limit 1"));
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    /** 即使原名没出现在提示词里，也把「原名 -> 资产名」明确写给模型。 */
    private static String buildReplacementHint(GenerationUnit unit, List<ReplicaElement> elements) {
        if (unit.getElementRefs() == null || unit.getElementRefs().isEmpty() || elements == null) {
            return null;
        }
        Set<String> refs = new LinkedHashSet<>(unit.getElementRefs());
        List<String> lines = new ArrayList<>();
        for (ReplicaElement element : elements) {
            if (!refs.contains(element.getElementKey()) || !"bound".equals(element.getStatus())) {
                continue;
            }
            if (StrUtil.isBlank(element.getAssetName())
                    || Objects.equals(element.getName(), element.getAssetName())) {
                continue;
            }
            lines.add(element.getName() + " → " + element.getAssetName());
        }
        return lines.isEmpty() ? null : "\n【要素替换】" + String.join("；", lines);
    }

    /** 按「原名 -> 替换名」批量改写文本，未绑定的要素保持原样。 */
    private static String replaceNames(String text, Map<String, String> replacements) {
        if (StrUtil.isBlank(text) || replacements == null || replacements.isEmpty()) {
            return text;
        }
        // 长名称优先替换，避免「女主」先命中把「女主的包」拆坏
        List<Map.Entry<String, String>> entries = new ArrayList<>(replacements.entrySet());
        entries.sort((left, right) -> Integer.compare(
                right.getKey().length(), left.getKey().length()));
        String result = text;
        for (Map.Entry<String, String> entry : entries) {
            result = replaceAll(result, entry.getKey(), entry.getValue());
        }
        return result;
    }

    private static String replaceAll(String text, String origin, String replacement) {
        if (StrUtil.isBlank(text) || StrUtil.isBlank(origin) || StrUtil.isBlank(replacement)
                || origin.equals(replacement)) {
            return text;
        }
        return text.replace(origin, replacement);
    }

    private static String buildAdaptationNotes(List<ReplicaElement> elements, AdaptRequest request) {
        List<String> notes = new ArrayList<>();
        for (ReplicaElement element : elements) {
            if ("bound".equals(element.getStatus())
                    && StrUtil.isNotBlank(element.getAssetName())
                    && !Objects.equals(element.getAssetName(), element.getName())) {
                notes.add(element.getName() + " → " + element.getAssetName());
            }
        }
        if (request != null && StrUtil.isNotBlank(request.getInstruction())) {
            notes.add("补充要求：" + request.getInstruction().trim());
        }
        return notes.isEmpty() ? "保留原片结构，未替换要素" : String.join("；", notes);
    }

    /**
     * 把模型语义改写的文字字段按 nodeKey/unitKey/beat.id 回填到蓝图；
     * 未命中的字段保持原样，随后机械替换仍会兜底要素名映射。
     */
    private static void applyTextRewrite(Blueprint target, TextRewrite rewrite) {
        if (target == null || rewrite == null) {
            return;
        }
        if (rewrite.getMeta() != null && target.getMeta() != null) {
            Meta meta = target.getMeta();
            if (StrUtil.isNotBlank(rewrite.getMeta().getTitle())) {
                meta.setTitle(rewrite.getMeta().getTitle());
            }
            if (StrUtil.isNotBlank(rewrite.getMeta().getSummary())) {
                meta.setSummary(rewrite.getMeta().getSummary());
            }
        }
        if (rewrite.getBeats() != null && target.getBeats() != null) {
            Map<String, Beat> byId = new LinkedHashMap<>();
            for (Beat beat : target.getBeats()) {
                if (StrUtil.isNotBlank(beat.getId())) {
                    byId.put(beat.getId(), beat);
                }
            }
            for (Beat source : rewrite.getBeats()) {
                Beat targetBeat = byId.get(source.getId());
                if (targetBeat == null) {
                    continue;
                }
                if (StrUtil.isNotBlank(source.getName())) {
                    targetBeat.setName(source.getName());
                }
                if (StrUtil.isNotBlank(source.getRole())) {
                    targetBeat.setRole(source.getRole());
                }
                if (StrUtil.isNotBlank(source.getSummary())) {
                    targetBeat.setSummary(source.getSummary());
                }
            }
        }
        if (rewrite.getNodes() != null && target.getNodes() != null) {
            Map<String, Node> byKey = new LinkedHashMap<>();
            for (Node node : target.getNodes()) {
                if (StrUtil.isNotBlank(node.getNodeKey())) {
                    byKey.put(node.getNodeKey(), node);
                }
            }
            for (Node source : rewrite.getNodes()) {
                Node targetNode = byKey.get(source.getNodeKey());
                if (targetNode == null) {
                    continue;
                }
                if (StrUtil.isNotBlank(source.getRole())) {
                    targetNode.setRole(source.getRole());
                }
                if (StrUtil.isNotBlank(source.getSummary())) {
                    targetNode.setSummary(source.getSummary());
                }
                if (source.getDialogue() != null && !source.getDialogue().isEmpty()) {
                    targetNode.setDialogue(source.getDialogue());
                }
                if (source.getGeneration() != null) {
                    Generation generation = targetNode.getGeneration();
                    if (generation == null) {
                        targetNode.setGeneration(source.getGeneration());
                    } else {
                        if (StrUtil.isNotBlank(source.getGeneration().getVideoPrompt())) {
                            generation.setVideoPrompt(source.getGeneration().getVideoPrompt());
                        }
                        if (StrUtil.isNotBlank(source.getGeneration().getNegativePrompt())) {
                            generation.setNegativePrompt(source.getGeneration().getNegativePrompt());
                        }
                        if (StrUtil.isNotBlank(source.getGeneration().getSound())) {
                            generation.setSound(source.getGeneration().getSound());
                        }
                    }
                }
            }
        }
        if (rewrite.getGenerationPlan() != null && rewrite.getGenerationPlan().getUnits() != null
                && target.getGenerationPlan() != null && target.getGenerationPlan().getUnits() != null) {
            Map<String, GenerationUnit> byKey = new LinkedHashMap<>();
            for (GenerationUnit unit : target.getGenerationPlan().getUnits()) {
                if (StrUtil.isNotBlank(unit.getUnitKey())) {
                    byKey.put(unit.getUnitKey(), unit);
                }
            }
            for (GenerationUnit source : rewrite.getGenerationPlan().getUnits()) {
                GenerationUnit targetUnit = byKey.get(source.getUnitKey());
                if (targetUnit == null) {
                    continue;
                }
                if (StrUtil.isNotBlank(source.getSummary())) {
                    targetUnit.setSummary(source.getSummary());
                }
                if (StrUtil.isNotBlank(source.getVideoPrompt())) {
                    targetUnit.setVideoPrompt(source.getVideoPrompt());
                }
            }
        }
    }

    /**
     * 直接生成：拿到剧本（蓝图）后，逐段调用视频模型生成，再 ffmpeg 合成成品。
     * 接口立即返回，前端轮询 job 状态；不再物化为项目分镜。
     */
    public GenerateResult generate(Long replicaId, Long userId) {
        ReplicaJob job = requireAccessible(replicaId, userId);
        if (isBusy(job)) {
            throw new BusinessException(409, "任务正在处理中，请稍后再试");
        }
        boolean canGenerate = STATUS_PARSED.equals(job.getStatus()) || STATUS_READY.equals(job.getStatus())
                || STATUS_GENERATED.equals(job.getStatus()) || STATUS_FAILED.equals(job.getStatus());
        if (!canGenerate) {
            throw new BusinessException(409, "请先完成解析并生成剧本");
        }
        ReplicaBlueprint sourceEntity = resolveGenerationSource(replicaId);
        Blueprint blueprint = parseBlueprint(sourceEntity);
        if (blueprint == null || blueprint.getGenerationPlan() == null
                || blueprint.getGenerationPlan().getUnits() == null
                || blueprint.getGenerationPlan().getUnits().isEmpty()) {
            throw new BusinessException(400, "剧本没有可生成的段落");
        }
        // 条件抢占，避免双击/多标签页重复提交
        int claimed = jobMapper.update(null, new LambdaUpdateWrapper<ReplicaJob>()
                .eq(ReplicaJob::getId, replicaId)
                .eq(ReplicaJob::getStatus, job.getStatus())
                .set(ReplicaJob::getStatus, STATUS_GENERATING)
                .set(ReplicaJob::getStage, "准备生成")
                .set(ReplicaJob::getProgress, 1)
                .set(ReplicaJob::getErrorMessage, null));
        if (claimed == 0) {
            throw new BusinessException(409, "任务状态已变化，请刷新后重试");
        }
        job.setStatus(STATUS_GENERATING);
        job.setStage("准备生成");
        job.setProgress(1);
        job.setErrorMessage(null);
        try {
            executor.execute(() -> doGenerate(replicaId));
        } catch (RuntimeException e) {
            job.setStatus(STATUS_FAILED);
            job.setStage("任务提交失败");
            job.setErrorMessage(truncate(
                    StrUtil.blankToDefault(e.getMessage(), "生成线程池繁忙"), 2048));
            jobMapper.updateById(job);
            throw new BusinessException(503, "生成任务提交失败，请稍后重试");
        }
        return GenerateResult.builder()
                .replicaId(replicaId)
                .status(STATUS_GENERATING)
                .stage("准备生成")
                .progress(1)
                .message("已开始逐段生成视频")
                .build();
    }

    /**
     * 解析/生成过程的 SSE 流：每 500ms 把数据库里的最新状态推给前端，
     * 到达非处理中状态后自动结束。前端进度条据此实时刷新，无需反复轮询详情。
     * <p>
     * 解析阶段额外合并 {@link #liveProgress} 里模型正在输出的剧本片段（preview）
     * 与已识别镜头数（draftShots），让前端边等边看到剧本逐镜头成形。
     */
    public Flux<ServerSentEvent<ProgressStream>> streamProgress(Long replicaId, Long userId) {
        requireAccessible(replicaId, userId);
        return Flux.interval(Duration.ofMillis(500))
                .startWith(0L)
                .map(tick -> jobMapper.selectById(replicaId))
                .map(latest -> {
                    ReplicaJob snapshot = latest == null ? new ReplicaJob() : latest;
                    ProgressStream live = liveProgress.get(replicaId);
                    return ProgressStream.builder()
                            .status(StrUtil.blankToDefault(snapshot.getStatus(), STATUS_FAILED))
                            .stage(snapshot.getStage())
                            .progress(snapshot.getProgress())
                            .message(snapshot.getErrorMessage())
                            .preview(live == null ? null : live.getPreview())
                            .draftShots(live == null ? null : live.getDraftShots())
                            .build();
                })
                .map(data -> ServerSentEvent.<ProgressStream>builder().data(data).build())
                .takeUntil(event -> !isProcessing(event.data().getStatus()));
    }

    private void doGenerate(Long replicaId) {
        ReplicaJob job = jobMapper.selectById(replicaId);
        if (job == null) {
            return;
        }
        List<GeneratedSegment> segments = new ArrayList<>();
        try {
            Blueprint blueprint = parseBlueprint(resolveGenerationSource(replicaId));
            List<GenerationUnit> units = blueprint.getGenerationPlan().getUnits();
            AiModel model = resolveGenerationModel(blueprint);
            List<ReplicaElement> elementList = elementMapper.selectList(
                    new LambdaQueryWrapper<ReplicaElement>()
                            .eq(ReplicaElement::getReplicaId, replicaId));
            Map<String, ReplicaElement> elements = elementList.stream()
                    .collect(Collectors.toMap(ReplicaElement::getElementKey, e -> e, (a, b) -> a));
            Map<String, Node> nodeMap = new LinkedHashMap<>();
            if (blueprint.getNodes() != null) {
                for (Node node : blueprint.getNodes()) {
                    nodeMap.put(node.getNodeKey(), node);
                }
            }
            // 断点续生成：上次已经成功的镜头直接复用，只补生成失败/缺失的镜头。
            Map<String, GeneratedSegment> reusable = new LinkedHashMap<>();
            List<GeneratedSegment> previous = parseSegments(job.getGeneratedSegments());
            if (previous != null) {
                for (GeneratedSegment seg : previous) {
                    if ("success".equals(seg.getStatus()) && StrUtil.isNotBlank(seg.getVideoUrl())) {
                        reusable.put(seg.getUnitKey(), seg);
                    }
                }
            }
            int total = units.size();
            List<VideoComposeService.ComposeSegment> composeSegments = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                GenerationUnit unit = units.get(i);
                GeneratedSegment segment = reusable.get(unit.getUnitKey());
                if (segment != null) {
                    updateStage(job, "复用第 " + (i + 1) + "/" + total + " 镜",
                            5 + (i * 88 / Math.max(1, total)));
                    segments.add(segment);
                    composeSegments.add(new VideoComposeService.ComposeSegment(
                            segment.getVideoUrl(), clipSecondsOf(unit)));
                    continue;
                }
                updateStage(job, "生成第 " + (i + 1) + "/" + total + " 镜",
                        5 + (i * 88 / Math.max(1, total)));
                segment = generateUnit(job, unit, elements, nodeMap, model);
                segments.add(segment);
                if (!"success".equals(segment.getStatus())) {
                    throw new IllegalStateException("镜头生成失败 " + (segment.getUnitKey() == null
                            ? "" : segment.getUnitKey()) + ": " + segment.getErrorMessage());
                }
                composeSegments.add(new VideoComposeService.ComposeSegment(
                        segment.getVideoUrl(), clipSecondsOf(unit)));
            }
            updateStage(job, "逐镜裁剪合成", 95);
            String finalUrl = videoComposeService.composeTrimmed(composeSegments, "videos/replica");
            job.setResultVideoUrl(finalUrl);
            job.setResultCoverUrl(null);
            job.setGeneratedSegments(JSON.writeValueAsString(segments));
            job.setStatus(STATUS_GENERATED);
            job.setStage("生成完成");
            job.setProgress(100);
            job.setErrorMessage(null);
            jobMapper.updateById(job);
            log.info("[Replica] 直接生成完成: replicaId={}, 段落数={}, 成品={}",
                    replicaId, total, finalUrl);
        } catch (Exception e) {
            log.error("[Replica] 直接生成失败: replicaId={}", replicaId, e);
            job.setStatus(STATUS_FAILED);
            job.setStage("生成失败");
            job.setErrorMessage(truncate(
                    StrUtil.blankToDefault(e.getMessage(), e.getClass().getSimpleName()), 2048));
            if (!segments.isEmpty()) {
                try {
                    job.setGeneratedSegments(JSON.writeValueAsString(segments));
                } catch (Exception ignored) {
                    // 忽略序列化失败，保留失败原因即可
                }
            }
            jobMapper.updateById(job);
        }
    }

    private GeneratedSegment generateUnit(ReplicaJob job, GenerationUnit unit,
                                          Map<String, ReplicaElement> elements,
                                          Map<String, Node> nodeMap, AiModel model) {
        String unitKey = unit.getUnitKey();
        try {
            String prompt = buildUnitPrompt(unit, nodeMap);
            String sourceFrameUrl = extractSourceFrame(job, unit);
            String referenceImageUrls = resolveReferenceImages(unit, elements, sourceFrameUrl);
            int duration = unit.getDurationSec() != null && unit.getDurationSec() > 0
                    ? Math.min(unit.getDurationSec(), MAX_GENERATION_SECONDS) : 5;
            VideoTask task = VideoTask.builder()
                    .prompt(prompt)
                    .generateMode("text2video")
                    .referenceImageUrls(referenceImageUrls)
                    .duration(duration)
                    .ratio(StrUtil.blankToDefault(job.getAspectRatio(), "9:16"))
                    .generateAudio(Boolean.TRUE.equals(unit.getGenerateAudio()))
                    .modelId(model.getId())
                    .count(1)
                    .userId(job.getUserId())
                    .build();
            generationModelCapabilityService.normalizeVideoTask(model, task);
            generationModelCapabilityService.validateVideoTask(model, task);
            VideoTask done = videoGenerationConsumer.submitAndWait(task, 30 * 60 * 1000L);
            List<VideoItem> items = videoGenerationService.listItems(done.getId());
            String videoUrl = items.stream()
                    .filter(item -> item.getStatus() != null && item.getStatus() == 1)
                    .map(VideoItem::getVideoUrl)
                    .filter(StrUtil::isNotBlank)
                    .findFirst()
                    .orElse(null);
            if (StrUtil.isBlank(videoUrl)) {
                throw new IllegalStateException("生成成功但未拿到视频地址");
            }
            return GeneratedSegment.builder()
                    .unitKey(unitKey)
                    .videoUrl(videoUrl)
                    .durationSec(duration)
                    .status("success")
                    .build();
        } catch (Exception e) {
            log.error("[Replica] 段落生成失败: replicaId={}, unit={}", job.getId(), unitKey, e);
            return GeneratedSegment.builder()
                    .unitKey(unitKey)
                    .status("failed")
                    .errorMessage(truncate(StrUtil.blankToDefault(
                            e.getMessage(), e.getClass().getSimpleName()), 1024))
                    .build();
        }
    }

    /** 提示词：单元视频提示词 + 台词 + 基础质感 + 负面约束 + 声音提示，保证有声生成时角色会念台词。 */
    private String buildUnitPrompt(GenerationUnit unit, Map<String, Node> nodeMap) {
        StringBuilder prompt = new StringBuilder(
                StrUtil.blankToDefault(unit.getVideoPrompt(), unit.getSummary()));
        String dialogue = collectDialogue(unit, nodeMap);
        if (StrUtil.isNotBlank(dialogue)) {
            prompt.append("\n对白：").append(dialogue);
        }
        prompt.append("\n").append(BASE_QUALITY_SUFFIX);
        if (StrUtil.isNotBlank(unit.getNegativePrompt())) {
            // 负面约束直接拼在正向提示词尾部，Seedance 对中文负向约束的有效写法
            prompt.append("\n").append(unit.getNegativePrompt().trim());
        }
        if (StrUtil.isNotBlank(unit.getSound())) {
            prompt.append("\n声音：").append(unit.getSound().trim());
        }
        String result = prompt.toString();
        return StrUtil.isBlank(result) ? "参考原片风格生成一段短视频" : result;
    }

    /** 生成单元需要裁剪到的成片时长（秒）：用真实时间轴差值，保留小数，供逐镜裁剪合成。 */
    private static double clipSecondsOf(GenerationUnit unit) {
        if (unit.getEndSec() == null || unit.getStartSec() == null) {
            return 0;
        }
        BigDecimal span = unit.getEndSec().subtract(unit.getStartSec());
        return span.signum() > 0 ? span.doubleValue() : 0;
    }

    /**
     * 组装段落参考图 JSON：原片该镜头起始帧放第一位（构图/光影参考），
     * 再拼上已绑定要素的替换图（角色/道具/场景）。
     */
    private String resolveReferenceImages(GenerationUnit unit, Map<String, ReplicaElement> elements,
                                          String sourceFrameUrl) {
        List<String> urls = new ArrayList<>();
        if (StrUtil.isNotBlank(sourceFrameUrl)) {
            urls.add(sourceFrameUrl);
        }
        if (unit.getElementRefs() != null && !unit.getElementRefs().isEmpty()) {
            for (String elementKey : unit.getElementRefs()) {
                ReplicaElement element = elements.get(elementKey);
                if (element == null || !"bound".equals(element.getStatus())) {
                    continue;
                }
                String url = StrUtil.blankToDefault(element.getAssetItemImageUrl(), element.getAssetCoverUrl());
                if (StrUtil.isNotBlank(url)) {
                    urls.add(url);
                }
            }
        }
        if (urls.isEmpty()) {
            return null;
        }
        try {
            return JSON.writeValueAsString(new LinkedHashSet<>(urls));
        } catch (IOException e) {
            log.warn("[Replica] 参考图序列化失败: unit={}", unit.getUnitKey());
            return null;
        }
    }

    /** 抽取原片该镜头起始帧作为生成参考（增强步骤，失败不影响生成）。 */
    private String extractSourceFrame(ReplicaJob job, GenerationUnit unit) {
        if (StrUtil.isBlank(job.getSourceVideoUrl()) || unit.getStartSec() == null) {
            return null;
        }
        return videoFrameExtractor.extractAt(job.getSourceVideoUrl(), unit.getStartSec());
    }

    /** 解析后为每个镜头抽取原片起始帧缩略图，供前端直观挑选要替换的镜头（增强步骤，失败不影响）。 */
    private void attachNodeFrames(ReplicaJob job, Blueprint blueprint) {
        if (blueprint == null || blueprint.getNodes() == null
                || StrUtil.isBlank(job.getSourceVideoUrl())) {
            return;
        }
        for (Node node : blueprint.getNodes()) {
            if (node.getStartSec() == null || StrUtil.isNotBlank(node.getFrameUrl())) {
                continue;
            }
            node.setFrameUrl(videoFrameExtractor.extractAt(job.getSourceVideoUrl(), node.getStartSec()));
        }
    }

    private AiModel resolveGenerationModel(Blueprint blueprint) {
        Long modelId = blueprint.getGenerationPlan() != null
                ? blueprint.getGenerationPlan().getModelId() : null;
        if (modelId != null) {
            AiModel configured = aiModelService.getById(modelId);
            if (configured != null && Integer.valueOf(MODEL_TYPE_VIDEO).equals(configured.getModelType())) {
                return configured;
            }
        }
        AiModel defaultModel = aiModelService.getDefaultByType(MODEL_TYPE_VIDEO);
        if (defaultModel != null) {
            return defaultModel;
        }
        List<AiModel> models = aiModelService.getListByType(MODEL_TYPE_VIDEO);
        if (models != null && !models.isEmpty()) {
            return models.get(0);
        }
        throw new BusinessException(400, "未配置可用的视频生成模型");
    }

    /** 复用物化前的蓝图选择逻辑：改编蓝图优先，绑定变更则回退原蓝图。 */
    private ReplicaBlueprint resolveGenerationSource(Long replicaId) {
        ReplicaBlueprint originalEntity = latestBlueprint(replicaId, STAGE_ORIGINAL);
        ReplicaBlueprint adaptedEntity = latestBlueprint(replicaId, STAGE_ADAPTED);
        if (adaptedEntity != null && originalEntity != null
                && !Objects.equals(adaptedEntity.getParentVersion(), originalEntity.getVersion())) {
            adaptedEntity = null;
        }
        List<ReplicaElement> elementList = elementMapper.selectList(
                new LambdaQueryWrapper<ReplicaElement>()
                        .eq(ReplicaElement::getReplicaId, replicaId));
        boolean hasBound = elementList.stream().anyMatch(e -> "bound".equals(e.getStatus()));
        if (adaptedEntity != null
                && !Objects.equals(adaptedEntity.getChecksum(), bindingSignature(elementList))) {
            if (hasBound) {
                throw new BusinessException(409, "要素绑定已变更，请重新生成新剧本");
            }
            adaptedEntity = null;
        }
        ReplicaBlueprint sourceEntity = adaptedEntity != null ? adaptedEntity : originalEntity;
        if (sourceEntity == null) {
            throw new BusinessException(400, "请先解析并确认复刻蓝图");
        }
        if (adaptedEntity == null && hasBound) {
            throw new BusinessException(409, "已绑定替换要素，请先生成新剧本");
        }
        return sourceEntity;
    }

    private boolean isBusy(ReplicaJob job) {
        return job != null && isProcessing(job.getStatus());
    }

    private boolean isProcessing(String status) {
        return STATUS_PARSING.equals(status) || STATUS_ADAPTING.equals(status)
                || STATUS_MATERIALIZING.equals(status)
                || STATUS_GENERATING.equals(status);
    }

    private void updateStage(ReplicaJob job, String stage, int progress) {
        job.setStage(stage);
        job.setProgress(progress);
        jobMapper.updateById(job);
    }

    /** 把改编后的生成单元物化成项目分镜，后续生成直接复用现有分镜生成链路。 */
    @Transactional
    public MaterializeResult materialize(Long replicaId, Long userId) {
        ReplicaJob job = requireAccessible(replicaId, userId);
        if (STATUS_PARSING.equals(job.getStatus()) || STATUS_ADAPTING.equals(job.getStatus())
                || STATUS_MATERIALIZING.equals(job.getStatus())
                || STATUS_GENERATING.equals(job.getStatus())) {
            throw new BusinessException(409, "任务正在处理中，请稍后再试");
        }
        if (STATUS_MATERIALIZED.equals(job.getStatus()) && job.getProjectId() != null) {
            throw new BusinessException(409, "该复刻任务已生成项目，请直接进入分镜页");
        }
        if (!STATUS_PARSED.equals(job.getStatus()) && !STATUS_READY.equals(job.getStatus())) {
            throw new BusinessException(409, "请先完成参考视频解析");
        }
        ReplicaBlueprint originalEntity = latestBlueprint(replicaId, STAGE_ORIGINAL);
        ReplicaBlueprint adaptedEntity = latestBlueprint(replicaId, STAGE_ADAPTED);
        if (adaptedEntity != null && originalEntity != null
                && !Objects.equals(adaptedEntity.getParentVersion(), originalEntity.getVersion())) {
            adaptedEntity = null;
        }
        List<ReplicaElement> elementList = elementMapper.selectList(
                new LambdaQueryWrapper<ReplicaElement>()
                        .eq(ReplicaElement::getReplicaId, replicaId));
        boolean hasBound = elementList.stream().anyMatch(e -> "bound".equals(e.getStatus()));
        // 绑定改过以后必须重新生成新剧本，否则物化的还是旧替换结果；
        // 若用户把替换全部取消了，则直接回到原剧本物化，不再要求重新生成新剧本
        if (adaptedEntity != null
                && !Objects.equals(adaptedEntity.getChecksum(), bindingSignature(elementList))) {
            if (hasBound) {
                throw new BusinessException(409, "要素绑定已变更，请重新生成新剧本");
            }
            adaptedEntity = null;
        }
        ReplicaBlueprint sourceEntity = adaptedEntity != null ? adaptedEntity : originalEntity;
        if (sourceEntity == null) {
            throw new BusinessException(400, "请先解析并确认复刻蓝图");
        }
        if (adaptedEntity == null && hasBound) {
            // 已有替换要素却没生成新剧本，直接物化会丢掉替换结果
            throw new BusinessException(409, "已绑定替换要素，请先生成新剧本");
        }
        Blueprint blueprint = parseBlueprint(sourceEntity);
        if (blueprint == null || blueprint.getGenerationPlan() == null
                || blueprint.getGenerationPlan().getUnits() == null
                || blueprint.getGenerationPlan().getUnits().isEmpty()) {
            throw new BusinessException(400, "蓝图没有可生成的单元");
        }
        // 物化会建项目/分镜，必须条件抢占，避免双击或多标签页重复建项目
        int claimed = jobMapper.update(null, new LambdaUpdateWrapper<ReplicaJob>()
                .eq(ReplicaJob::getId, replicaId)
                .eq(ReplicaJob::getStatus, job.getStatus())
                .set(ReplicaJob::getStatus, STATUS_MATERIALIZING)
                .set(ReplicaJob::getStage, "创建项目")
                .set(ReplicaJob::getProgress, 20));
        if (claimed == 0) {
            throw new BusinessException(409, "任务状态已变化，请刷新后重试");
        }
        job.setStatus(STATUS_MATERIALIZING);
        job.setStage("创建项目");
        job.setProgress(20);

        Project project = createProject(job, adaptedEntity != null);
        ProjectWorkspaceOverview overview = projectService.getWorkspaceOverview(project.getId());
        Storyboard storyboard = overview.storyboard();
        if (storyboard == null) {
            overview = projectService.initializeWorkspace(project.getId());
            storyboard = overview.storyboard();
        }
        if (storyboard == null) {
            throw new BusinessException(500, "项目分镜容器初始化失败: " + project.getId());
        }

        StoryboardEpisode episode = ensureEpisode(storyboard.getId(), job.getProjectName());
        Map<String, ReplicaElement> elements = elementList.stream()
                .collect(Collectors.toMap(ReplicaElement::getElementKey, e -> e, (a, b) -> a));
        Map<String, Node> nodeMap = new LinkedHashMap<>();
        if (blueprint.getNodes() != null) {
            for (Node node : blueprint.getNodes()) {
                nodeMap.put(node.getNodeKey(), node);
            }
        }
        List<StoryboardItem> items = new ArrayList<>();
        List<GenerationUnit> units = blueprint.getGenerationPlan().getUnits();
        for (int i = 0; i < units.size(); i++) {
            items.add(buildItem(job, units.get(i), elements, nodeMap,
                    storyboard.getId(), episode.getId(), i));
        }
        StoryboardScene scene = StoryboardScene.builder()
                .storyboardId(storyboard.getId())
                .episodeId(episode.getId())
                .sceneNumber("1-1")
                .sceneHeading("参考视频复刻场次")
                .sortOrder(0)
                .status(1)
                .build();
        StoryboardScene saved = storyboardService.createSceneWithItems(scene, items);

        job.setProjectId(project.getId());
        job.setStatus(STATUS_MATERIALIZED);
        job.setStage("已进入分镜生成");
        job.setProgress(100);
        job.setCurrentBlueprintId(sourceEntity.getId());
        job.setErrorMessage(null);
        jobMapper.updateById(job);
        log.info("[Replica] 物化完成: replicaId={}, projectId={}, sceneId={}, items={}",
                replicaId, project.getId(), saved.getId(), items.size());
        return MaterializeResult.builder()
                .projectId(project.getId())
                .storyboardId(storyboard.getId())
                .storyboardEpisodeId(episode.getId())
                .storyboardSceneId(saved.getId())
                .itemCount(items.size())
                .message("已创建项目与分镜，可进入分镜页直接生成视频")
                .build();
    }

    private Project createProject(ReplicaJob job, boolean adapted) {
        String name = StrUtil.blankToDefault(job.getProjectName(),
                "参考视频复刻 " + LocalDate.now());
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("source", "replica-studio");
        properties.put("replicaId", job.getId());
        properties.put("type", StrUtil.blankToDefault(StrUtil.trimToNull(job.getProjectType()), "宣传片"));
        properties.put("aspectRatio", StrUtil.blankToDefault(StrUtil.trimToNull(job.getAspectRatio()), "9:16"));
        properties.put("sourceVideoUrl", job.getSourceVideoUrl());
        properties.put("replicaStage", adapted ? STAGE_ADAPTED : STAGE_ORIGINAL);
        if (StrUtil.isNotBlank(job.getCategory())) {
            properties.put("category", job.getCategory().trim());
        }
        if (StrUtil.isNotBlank(job.getPlatform())) {
            properties.put("platform", job.getPlatform().trim());
        }
        if (StrUtil.isNotBlank(job.getExtraRequirement())) {
            properties.put("extraRequirement", job.getExtraRequirement().trim());
        }
        String propertiesJson;
        try {
            propertiesJson = JSON.writeValueAsString(properties);
        } catch (IOException e) {
            throw new BusinessException(500, "序列化项目属性失败: " + e.getMessage());
        }
        Project project = Project.builder()
                .name(name + " · 复刻")
                // 复刻分组与项目分组是两棵独立的树，物化成项目时不带入复刻分组 id
                .groupId(null)
                .description("由参考视频复刻生成")
                .properties(propertiesJson)
                // 项目表 art_style 只有 64，复刻任务表允许 128，入库前按项目表截断
                .artStyle(truncate(StrUtil.trimToNull(job.getArtStyle()), 64))
                .build();
        project.setName(truncate(project.getName(), 255));
        return projectService.create(project, job.getUserId());
    }

    private StoryboardEpisode ensureEpisode(Long storyboardId, String title) {
        List<StoryboardEpisode> episodes = storyboardService.listEpisodes(storyboardId);
        if (episodes != null && !episodes.isEmpty()) {
            return episodes.get(0);
        }
        return storyboardService.createEpisode(StoryboardEpisode.builder()
                .storyboardId(storyboardId)
                .episodeNumber(1)
                .title(truncate(StrUtil.blankToDefault(title, "第 1 集"), 200))
                .sortOrder(0)
                .status(1)
                .build());
    }

    private StoryboardItem buildItem(ReplicaJob job, GenerationUnit unit,
                                     Map<String, ReplicaElement> elements,
                                     Map<String, Node> nodes,
                                     Long storyboardId, Long episodeId, int index) {
        List<Long> characterIds = new ArrayList<>();
        List<Long> propIds = new ArrayList<>();
        Long sceneAssetItemId = null;
        if (unit.getElementRefs() != null) {
            for (String elementKey : unit.getElementRefs()) {
                ReplicaElement element = elements.get(elementKey);
                if (element == null || !"bound".equals(element.getStatus())
                        || element.getAssetItemId() == null) {
                    continue;
                }
                if ("character".equals(element.getType())) {
                    characterIds.add(element.getAssetItemId());
                } else if ("scene".equals(element.getType()) && sceneAssetItemId == null) {
                    sceneAssetItemId = element.getAssetItemId();
                } else if ("prop".equals(element.getType())) {
                    propIds.add(element.getAssetItemId());
                }
            }
        }
        String dialogue = collectDialogue(unit, nodes);
        Node firstNode = unit.getNodeKeys() == null || unit.getNodeKeys().isEmpty()
                ? null : nodes.get(unit.getNodeKeys().get(0));
        String shotType = firstNode != null && firstNode.getShotLanguage() != null
                ? firstNode.getShotLanguage().getShotType() : null;
        String cameraMovement = firstNode != null && firstNode.getShotLanguage() != null
                ? firstNode.getShotLanguage().getCameraMovement() : null;
        String cameraAngle = firstNode != null && firstNode.getShotLanguage() != null
                ? firstNode.getShotLanguage().getCameraAngle() : null;
        String transition = firstNode != null && firstNode.getShotLanguage() != null
                ? firstNode.getShotLanguage().getTransition() : null;
        // 分镜表字段有长度上限，模型输出可能更长，入库前统一截断
        shotType = StrUtil.isBlank(shotType) ? null : StrUtil.sub(shotType, 0, 32);
        cameraMovement = StrUtil.isBlank(cameraMovement) ? null : StrUtil.sub(cameraMovement, 0, 64);
        cameraAngle = StrUtil.isBlank(cameraAngle) ? null : StrUtil.sub(cameraAngle, 0, 64);
        transition = StrUtil.isBlank(transition) ? null : StrUtil.sub(transition, 0, 64);
        Map<String, Object> custom = new LinkedHashMap<>();
        if (unit.getStartSec() != null) {
            custom.put("startSec", unit.getStartSec());
        }
        if (unit.getEndSec() != null) {
            custom.put("endSec", unit.getEndSec());
        }
        custom.put("replicaId", job.getId());
        custom.put("replicaUnitKey", unit.getUnitKey());
        custom.put("replicaNodeKeys", unit.getNodeKeys());
        custom.put("generationStrategy", unit.getStrategy());
        custom.put("maxClipSeconds", MAX_GENERATION_SECONDS);
        custom.put("sourceVideoUrl", job.getSourceVideoUrl());
        if (StrUtil.isNotBlank(unit.getNegativePrompt())) {
            custom.put("negativePrompt", unit.getNegativePrompt());
        }
        if (StrUtil.isNotBlank(unit.getSound())) {
            custom.put("sound", unit.getSound());
        }
        String customJson = null;
        try {
            customJson = JSON.writeValueAsString(custom);
        } catch (IOException e) {
            log.warn("[Replica] 序列化镜头扩展失败: unit={}", unit.getUnitKey());
        }
        String summary = StrUtil.blankToDefault(unit.getSummary(), "复刻片段 " + (index + 1));
        return StoryboardItem.builder()
                .storyboardId(storyboardId)
                .storyboardEpisodeId(episodeId)
                .sortOrder(index)
                .shotNumber(String.valueOf(index + 1))
                .content(summary)
                .sceneExpectation(summary)
                .videoPrompt(StrUtil.blankToDefault(unit.getVideoPrompt(), summary))
                .dialogue(dialogue)
                .shotType(shotType)
                .cameraMovement(cameraMovement)
                .cameraAngle(cameraAngle)
                .transition(transition)
                .duration(unit.getDurationSec() == null ? null : BigDecimal.valueOf(unit.getDurationSec()))
                .characterIds(toIdJson(characterIds))
                .propIds(toIdJson(propIds))
                .sceneAssetItemId(sceneAssetItemId)
                .customData(customJson)
                .aiGenerated(true)
                .status(1)
                .build();
    }

    /** 把一个生成单元覆盖的镜头台词汇总到分镜条目，保证生成时能补全人声。 */
    private static String collectDialogue(GenerationUnit unit, Map<String, Node> nodes) {
        if (unit.getNodeKeys() == null || unit.getNodeKeys().isEmpty() || nodes == null) {
            return null;
        }
        List<String> lines = new ArrayList<>();
        for (String nodeKey : unit.getNodeKeys()) {
            Node node = nodes.get(nodeKey);
            if (node == null || node.getDialogue() == null) {
                continue;
            }
            for (Dialogue line : node.getDialogue()) {
                if (StrUtil.isBlank(line.getText())) {
                    continue;
                }
                lines.add(StrUtil.isBlank(line.getSpeaker())
                        ? line.getText() : line.getSpeaker() + "：" + line.getText());
            }
        }
        return lines.isEmpty() ? null : String.join("；", lines);
    }

    private static String toIdJson(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        try {
            return JSON.writeValueAsString(new LinkedHashSet<>(ids));
        } catch (IOException e) {
            return null;
        }
    }
}