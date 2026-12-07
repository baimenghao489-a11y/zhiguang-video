package com.stonewu.fusion.service.generation;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.ai.AiModel;
import com.stonewu.fusion.service.ai.model.AiModelMetadata;
import com.stonewu.fusion.service.ai.model.AiModelMetadataResolver;
import com.stonewu.fusion.entity.generation.ImageTask;
import com.stonewu.fusion.entity.generation.VideoTask;
import com.stonewu.fusion.service.ai.ModelPresetService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 生成模型能力解析与输入校验。
 * <p>
 * 目标：在真正发起平台请求前，就能根据当前模型能力给出稳定、可解释的错误，避免静默忽略或将错误延后到平台侧。
 */
@Service
@Slf4j
public class GenerationModelCapabilityService {

    private final AiModelMetadataResolver aiModelMetadataResolver;
    private final ModelPresetService modelPresetService;
    private final ReferenceImageTransportService referenceImageTransportService;

    @Autowired
    public GenerationModelCapabilityService(AiModelMetadataResolver aiModelMetadataResolver,
                                            ModelPresetService modelPresetService,
                                            ReferenceImageTransportService referenceImageTransportService) {
        this.aiModelMetadataResolver = aiModelMetadataResolver;
        this.modelPresetService = modelPresetService;
        this.referenceImageTransportService = referenceImageTransportService;
    }

    /** Compatibility constructor for focused unit tests. */
    public GenerationModelCapabilityService(AiModelMetadataResolver aiModelMetadataResolver,
                                            ModelPresetService modelPresetService) {
        this(aiModelMetadataResolver, modelPresetService, null);
    }

    public ImageModelCapability resolveImageCapability(AiModel model) {
        return resolveImageCapability(model, aiModelMetadataResolver.resolvePlatform(model));
    }

    public ImageModelCapability resolveImageCapability(AiModel model, String platform) {
        JSONObject config = getMergedModelConfig(model);

        Boolean supportsReferenceImages = getBoolean(config,
                "supportReferenceImages", "supportsReferenceImages", "supportRefImages", "supportImageReferences");
        Integer minReferenceImages = getInteger(config, "minReferenceImages", "minRefImages");
        Integer maxReferenceImages = getInteger(config, "maxReferenceImages", "maxRefImages");
        List<String> referenceImageInputFormats = normalizeReferenceImageInputFormats(config);
        boolean supportsReferenceImageUrlInput = containsInputFormat(referenceImageInputFormats, "url");
        boolean supportsReferenceImageBase64Input = Boolean.TRUE.equals(getBoolean(config, "supportDataUriInput"))
                || containsInputFormat(referenceImageInputFormats, "data_uri", "base64");

        // 尺寸相关能力
        Integer defaultWidth = getInteger(config, "defaultWidth");
        Integer defaultHeight = getInteger(config, "defaultHeight");
        Integer minPixels = getInteger(config, "minPixels");
        Integer maxPixels = getInteger(config, "maxPixels");
        List<String> supportedSizes = getStringList(config, "supportedSizes");
        List<String> supportedAspectRatios = getStringList(config, "supportedAspectRatios");

        boolean finalSupportsReferenceImages = supportsReferenceImages != null
                ? supportsReferenceImages : false;
        int finalMinReferenceImages = minReferenceImages != null
                ? Math.max(minReferenceImages, 0) : 0;
        Integer finalMaxReferenceImages = maxReferenceImages != null ? Math.max(maxReferenceImages, 0) : null;

        if (!finalSupportsReferenceImages) {
            finalMinReferenceImages = 0;
            finalMaxReferenceImages = 0;
        }

        return new ImageModelCapability(finalSupportsReferenceImages, finalMinReferenceImages, finalMaxReferenceImages,
                referenceImageInputFormats, supportsReferenceImageUrlInput, supportsReferenceImageBase64Input,
                defaultWidth, defaultHeight, minPixels, maxPixels, supportedSizes, supportedAspectRatios);
    }

    public VideoModelCapability resolveVideoCapability(AiModel model) {
        return resolveVideoCapability(model, aiModelMetadataResolver.resolvePlatform(model));
    }

    public VideoModelCapability resolveVideoCapability(AiModel model, String platform) {
        JSONObject config = getMergedModelConfig(model);

        Boolean supportsFirstFrame = getBoolean(config,
                "supportFirstFrame", "supportsFirstFrame", "allowFirstFrame", "supportStartImage");
        Boolean supportsLastFrame = getBoolean(config,
                "supportLastFrame", "supportsLastFrame", "allowLastFrame", "supportEndImage");
        Boolean supportsReferenceImages = getBoolean(config,
                "supportReferenceImages", "supportsReferenceImages", "supportRefImages", "supportImageReferences");
        Boolean supportsReferenceVideos = getBoolean(config,
                "supportReferenceVideos", "supportsReferenceVideos", "supportRefVideos", "supportVideoReferences");
        Boolean supportsReferenceAudios = getBoolean(config,
                "supportReferenceAudios", "supportsReferenceAudios", "supportRefAudios", "supportAudioReferences");
        List<String> referenceImageInputFormats = normalizeReferenceImageInputFormats(config);
        boolean supportsReferenceImageUrlInput = containsInputFormat(referenceImageInputFormats, "url");
        boolean supportsReferenceImageBase64Input = Boolean.TRUE.equals(getBoolean(config, "supportDataUriInput"))
                || containsInputFormat(referenceImageInputFormats, "data_uri", "base64");

        Integer minImageInputs = getInteger(config, "minImageInputs", "minImages");
        Integer maxImageInputs = getInteger(config, "maxImageInputs", "maxImages");
        Integer maxReferenceImages = getInteger(config, "maxReferenceImages", "maxRefImages");
        Integer maxReferenceVideos = getInteger(config, "maxReferenceVideos", "maxRefVideos");
        Integer maxReferenceAudios = getInteger(config, "maxReferenceAudios", "maxRefAudios");

        // 输入模式互斥标志
        Boolean exclusiveInputModes = getBoolean(config, "exclusiveInputModes", "mutuallyExclusiveInputModes");
        Boolean referenceAudioRequiresVisualInput = getBoolean(config,
                "referenceAudioRequiresVisualInput", "audioRequiresVisualInput");
        Boolean supportCameraFixed = getBoolean(config, "supportCameraFixed");

        // 支持的比例、分辨率、时长
        List<String> supportedAspectRatios = getStringList(config, "supportedAspectRatios");
        List<String> supportedResolutions = getStringList(config, "supportedResolutions");
        Integer minDuration = getInteger(config, "minDuration");
        Integer maxDuration = getInteger(config, "maxDuration");
        Integer defaultDuration = getInteger(config, "defaultDuration");

        boolean finalSupportsFirstFrame = supportsFirstFrame != null
                ? supportsFirstFrame : false;
        boolean finalSupportsLastFrame = supportsLastFrame != null
                ? supportsLastFrame : false;
        boolean finalSupportsReferenceImages = supportsReferenceImages != null
                ? supportsReferenceImages : false;
        boolean finalSupportsReferenceVideos = supportsReferenceVideos != null
                ? supportsReferenceVideos : false;
        boolean finalSupportsReferenceAudios = supportsReferenceAudios != null
                ? supportsReferenceAudios : false;
        boolean finalExclusiveInputModes = Boolean.TRUE.equals(exclusiveInputModes);
        boolean finalReferenceAudioRequiresVisualInput = Boolean.TRUE.equals(referenceAudioRequiresVisualInput);
        boolean finalSupportCameraFixed = Boolean.TRUE.equals(supportCameraFixed);

        int finalMinImageInputs = minImageInputs != null ? Math.max(minImageInputs, 0) : 0;
        Integer finalMaxImageInputs = maxImageInputs != null ? Math.max(maxImageInputs, 0) : null;
        Integer finalMaxReferenceImages = maxReferenceImages != null ? Math.max(maxReferenceImages, 0) : null;
        Integer finalMaxReferenceVideos = maxReferenceVideos != null ? Math.max(maxReferenceVideos, 0) : null;
        Integer finalMaxReferenceAudios = maxReferenceAudios != null ? Math.max(maxReferenceAudios, 0) : null;

        if (!finalSupportsReferenceImages) {
            finalMaxReferenceImages = 0;
        }
        if (!finalSupportsReferenceVideos) {
            finalMaxReferenceVideos = 0;
        }
        if (!finalSupportsReferenceAudios) {
            finalMaxReferenceAudios = 0;
        }

        return new VideoModelCapability(
                finalSupportsFirstFrame,
                finalSupportsLastFrame,
                finalSupportsReferenceImages,
                finalSupportsReferenceVideos,
                finalSupportsReferenceAudios,
                referenceImageInputFormats,
                supportsReferenceImageUrlInput,
                supportsReferenceImageBase64Input,
                finalMinImageInputs,
                finalMaxImageInputs,
                finalMaxReferenceImages,
                finalMaxReferenceVideos,
                finalMaxReferenceAudios,
                finalExclusiveInputModes,
                finalReferenceAudioRequiresVisualInput,
                finalSupportCameraFixed,
                supportedAspectRatios,
                supportedResolutions,
                minDuration,
                maxDuration,
                defaultDuration
        );
    }

    public void validateImageTask(AiModel model, ImageTask task) {
        validateImageTask(model, task, aiModelMetadataResolver.resolvePlatform(model));
    }

    public void validateImageTask(AiModel model, ImageTask task, String platform) {
        if (model == null || task == null) {
            return;
        }
        ImageModelCapability capability = resolveImageCapability(model, platform);
        List<String> referenceImages = parseJsonUrls(task.getRefImageUrls(), "refImageUrls");

        if (!referenceImages.isEmpty() && !capability.supportsReferenceImages()) {
            throw new BusinessException("当前图片模型 " + modelLabel(model)
                    + " 不支持参考图输入，请不要传 imageUrls；如需图生图，请切换到支持参考图的模型。");
        }

        if (capability.maxReferenceImages() != null && referenceImages.size() > capability.maxReferenceImages()) {
            throw new BusinessException("当前图片模型 " + modelLabel(model)
                    + " 最多支持 " + capability.maxReferenceImages() + " 张参考图，当前传入了 " + referenceImages.size() + " 张。");
        }

        if (capability.minReferenceImages() > 0 && !referenceImages.isEmpty()
                && referenceImages.size() < capability.minReferenceImages()) {
            throw new BusinessException("当前图片模型 " + modelLabel(model)
                    + " 至少需要 " + capability.minReferenceImages() + " 张参考图，当前仅传入了 " + referenceImages.size() + " 张。");
        }

        // 尺寸校验：支持的尺寸列表检查
        if (!capability.supportedSizes().isEmpty()
                && task.getWidth() != null && task.getHeight() != null
                && task.getWidth() > 0 && task.getHeight() > 0) {
            String requestedSize = task.getWidth() + "x" + task.getHeight();
            boolean sizeSupported = capability.supportedSizes().stream()
                    .anyMatch(s -> s.equalsIgnoreCase(requestedSize));
            if (!sizeSupported) {
                // 不直接报错，交给 resolveDefaultSize 自动调整；这里只做提示
                log.debug("请求尺寸 {} 不在模型支持列表 {} 中，将自动调整", requestedSize, capability.supportedSizes());
            }
        }

        if (referenceImageTransportService != null) {
            referenceImageTransportService.validateInputs(model, getMergedModelConfig(model), referenceImages);
        }
    }

    public void validateVideoTask(AiModel model, VideoTask task) {
        validateVideoTask(model, task, aiModelMetadataResolver.resolvePlatform(model));
    }

    /**
     * 规范化视频任务输入：根据模型能力自动调整参数，避免互斥冲突。
     * <p>
     * 主要处理：
     * 1. 首尾帧模式与多模态参考模式互斥时，自动选择最优模式
     * 2. 不支持的输入自动移除并融合到 prompt
     * 3. 参考音频需要视觉输入时的自动补充
     *
     * @param model 视频模型
     * @param task  视频任务（会被修改）
     */
    public void normalizeVideoTask(AiModel model, VideoTask task) {
        if (model == null || task == null) {
            return;
        }
        VideoModelCapability capability = resolveVideoCapability(model);
        List<String> referenceImages = parseJsonUrls(task.getReferenceImageUrls(), "referenceImageUrls");
        List<String> referenceVideos = parseJsonUrls(task.getReferenceVideoUrls(), "referenceVideoUrls");
        List<String> referenceAudios = parseJsonUrls(task.getReferenceAudioUrls(), "referenceAudioUrls");
        boolean hasFirstFrame = StrUtil.isNotBlank(task.getFirstFrameImageUrl());
        boolean hasLastFrame = StrUtil.isNotBlank(task.getLastFrameImageUrl());
        boolean hasFrameInputs = hasFirstFrame || hasLastFrame;
        boolean hasReferenceMedia = !referenceImages.isEmpty()
                || !referenceVideos.isEmpty() || !referenceAudios.isEmpty();

        // 1. 互斥模式自动选择
        if (capability.exclusiveInputModes() && hasFrameInputs && hasReferenceMedia) {
            // 决策策略：
            // - 有参考图且参考图数量 >= 2（角色+风格等多参考）→ 选参考图模式，首尾帧描述融入 prompt
            // - 只有 1 张参考图（风格图）且有首帧 → 选首尾帧模式，风格描述融入 prompt
            // - 其他情况 → 选参考图模式（信息更丰富）
            boolean preferReferenceMode = referenceImages.size() >= 2
                    || !referenceVideos.isEmpty()
                    || !referenceAudios.isEmpty();

            if (preferReferenceMode) {
                // 选参考图模式：移除首尾帧，把首帧画面描述加到 prompt
                log.info("[视频任务规范化] 模型 {} 首尾帧与参考模式互斥，选择多模态参考模式，" +
                                "首帧={}, 尾帧={}, 参考图={}张, 参考视频={}个, 参考音频={}个",
                        modelLabel(model), hasFirstFrame ? "有" : "无", hasLastFrame ? "有" : "无",
                        referenceImages.size(), referenceVideos.size(), referenceAudios.size());

                StringBuilder promptAddition = new StringBuilder();
                if (hasFirstFrame) {
                    promptAddition.append("\n[重要] 视频开头画面请与提供的首帧参考图保持一致的场景和构图。");
                }
                if (hasLastFrame) {
                    promptAddition.append("\n[重要] 视频结尾画面请与提供的尾帧参考图保持一致。");
                }
                task.setPrompt(task.getPrompt() + promptAddition);
                task.setFirstFrameImageUrl(null);
                task.setLastFrameImageUrl(null);
                // generateMode 从 image2video 改为 text2video
                task.setGenerateMode("text2video");
            } else {
                // 选首尾帧模式：移除参考媒体，把描述加到 prompt
                log.info("[视频任务规范化] 模型 {} 首尾帧与参考模式互斥，选择首尾帧模式，" +
                                "首帧={}, 尾帧={}, 参考图={}张",
                        modelLabel(model), hasFirstFrame ? "有" : "无", hasLastFrame ? "有" : "无",
                        referenceImages.size());

                StringBuilder promptAddition = new StringBuilder();
                if (!referenceImages.isEmpty()) {
                    promptAddition.append("\n[重要] 画面风格、角色形象请参考提供的风格参考图，保持一致的视觉风格和人物特征。");
                }
                task.setPrompt(task.getPrompt() + promptAddition);
                task.setReferenceImageUrls(null);
                task.setReferenceVideoUrls(null);
                task.setReferenceAudioUrls(null);
            }
        }

        // 2. 不支持的输入自动移除
        if (hasFirstFrame && !capability.supportsFirstFrame()) {
            log.info("[视频任务规范化] 模型 {} 不支持首帧，已移除 firstFrameImageUrl", modelLabel(model));
            task.setFirstFrameImageUrl(null);
        }
        if (hasLastFrame && !capability.supportsLastFrame()) {
            log.info("[视频任务规范化] 模型 {} 不支持尾帧，已移除 lastFrameImageUrl", modelLabel(model));
            task.setLastFrameImageUrl(null);
        }
        if (!referenceImages.isEmpty() && !capability.supportsReferenceImages()) {
            log.info("[视频任务规范化] 模型 {} 不支持参考图，已移除 referenceImageUrls", modelLabel(model));
            task.setReferenceImageUrls(null);
        }
        if (!referenceVideos.isEmpty() && !capability.supportsReferenceVideos()) {
            log.info("[视频任务规范化] 模型 {} 不支持参考视频，已移除 referenceVideoUrls", modelLabel(model));
            task.setReferenceVideoUrls(null);
        }
        if (!referenceAudios.isEmpty() && !capability.supportsReferenceAudios()) {
            log.info("[视频任务规范化] 模型 {} 不支持参考音频，已移除 referenceAudioUrls", modelLabel(model));
            task.setReferenceAudioUrls(null);
        }

        // 3. 参考音频需要视觉输入：如果只有音频没有视觉，补充提示
        if (capability.referenceAudioRequiresVisualInput()
                && StrUtil.isNotBlank(task.getReferenceAudioUrls())
                && StrUtil.isBlank(task.getFirstFrameImageUrl())
                && StrUtil.isBlank(task.getReferenceImageUrls())
                && StrUtil.isBlank(task.getReferenceVideoUrls())) {
            log.warn("[视频任务规范化] 模型 {} 参考音频需要视觉输入，但当前没有任何视觉参考", modelLabel(model));
            // 不强行报错，交给后续 validate 处理或平台返回错误
        }

        // 4. duration 自动归一化：空值用默认值，超出范围夹取
        Integer minDuration = capability.minDuration();
        Integer maxDuration = capability.maxDuration();
        Integer defaultDuration = capability.defaultDuration();
        Integer taskDuration = task.getDuration();

        if (taskDuration == null || taskDuration <= 0) {
            if (defaultDuration != null && defaultDuration > 0) {
                log.debug("[视频任务规范化] 模型 {} duration 为空，使用默认值 {}s", modelLabel(model), defaultDuration);
                task.setDuration(defaultDuration);
            }
        } else {
            int normalized = taskDuration;
            boolean changed = false;
            if (minDuration != null && minDuration > 0 && normalized < minDuration) {
                normalized = minDuration;
                changed = true;
            }
            if (maxDuration != null && maxDuration > 0 && normalized > maxDuration) {
                normalized = maxDuration;
                changed = true;
            }
            if (changed) {
                log.info("[视频任务规范化] 模型 {} duration {}s 超出范围 [{}, {}]，自动修正为 {}s",
                        modelLabel(model), taskDuration,
                        minDuration != null ? minDuration : "不限",
                        maxDuration != null ? maxDuration : "不限",
                        normalized);
                task.setDuration(normalized);
            }
        }

        // 5. ratio 自动归一化：不支持的比例自动替换为第一个支持的比例
        String taskRatio = task.getRatio();
        List<String> supportedRatios = capability.supportedAspectRatios();
        if (StrUtil.isNotBlank(taskRatio) && !supportedRatios.isEmpty()
                && !supportedRatios.contains(taskRatio) && !supportedRatios.contains("adaptive")) {
            String fallbackRatio = supportedRatios.get(0);
            log.info("[视频任务规范化] 模型 {} 不支持比例 {}，自动修正为 {}",
                    modelLabel(model), taskRatio, fallbackRatio);
            task.setRatio(fallbackRatio);
        }

        // 6. resolution 自动归一化：不支持的分辨率自动替换为第一个支持的分辨率
        String taskResolution = task.getResolution();
        List<String> supportedResolutions = capability.supportedResolutions();
        if (StrUtil.isNotBlank(taskResolution) && !supportedResolutions.isEmpty()
                && !supportedResolutions.contains(taskResolution)) {
            String fallbackResolution = supportedResolutions.get(0);
            log.info("[视频任务规范化] 模型 {} 不支持分辨率 {}，自动修正为 {}",
                    modelLabel(model), taskResolution, fallbackResolution);
            task.setResolution(fallbackResolution);
        }
    }

    public void validateVideoTask(AiModel model, VideoTask task, String platform) {
        if (model == null || task == null) {
            return;
        }
        JSONObject config = getMergedModelConfig(model);
        VideoModelCapability capability = resolveVideoCapability(model, platform);
        List<String> referenceImages = parseJsonUrls(task.getReferenceImageUrls(), "referenceImageUrls");
        List<String> referenceVideos = parseJsonUrls(task.getReferenceVideoUrls(), "referenceVideoUrls");
        List<String> referenceAudios = parseJsonUrls(task.getReferenceAudioUrls(), "referenceAudioUrls");
        boolean hasFirstFrame = StrUtil.isNotBlank(task.getFirstFrameImageUrl());
        boolean hasLastFrame = StrUtil.isNotBlank(task.getLastFrameImageUrl());
        int totalImageInputs = referenceImages.size() + (hasFirstFrame ? 1 : 0) + (hasLastFrame ? 1 : 0);
        boolean hasFrameInputs = hasFirstFrame || hasLastFrame;

        // 互斥校验（经过 normalize 后理论上不会触发，作为兜底）
        if (capability.exclusiveInputModes() && hasFrameInputs
                && (!referenceImages.isEmpty() || !referenceVideos.isEmpty() || !referenceAudios.isEmpty())) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 的首帧/首尾帧模式与多模态参考模式互斥，请只选择一种输入方式。");
        }

        if (capability.referenceAudioRequiresVisualInput() && !referenceAudios.isEmpty()
                && !hasFrameInputs && referenceImages.isEmpty() && referenceVideos.isEmpty()) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 不支持仅输入参考音频，请同时传入参考图片或参考视频。");
        }

        if (hasFirstFrame && !capability.supportsFirstFrame()) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 不支持首帧图输入，请不要传 firstFrameImageUrl。");
        }
        if (hasLastFrame && !capability.supportsLastFrame()) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 不支持尾帧图输入，请不要传 lastFrameImageUrl。");
        }
        if (!referenceImages.isEmpty() && !capability.supportsReferenceImages()) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 不支持 referenceImageUrls，请改用支持多图参考的模型。");
        }
        if (!referenceVideos.isEmpty() && !capability.supportsReferenceVideos()) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 不支持 referenceVideoUrls。");
        }
        if (!referenceAudios.isEmpty() && !capability.supportsReferenceAudios()) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 不支持 referenceAudioUrls。");
        }

        if (capability.minImageInputs() > 0 && totalImageInputs < capability.minImageInputs()) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 至少需要 " + capability.minImageInputs() + " 张图片输入，请传 firstFrameImageUrl、lastFrameImageUrl 或 referenceImageUrls。");
        }
        if (capability.maxImageInputs() != null && totalImageInputs > capability.maxImageInputs()) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 最多支持 " + capability.maxImageInputs() + " 张图片输入，当前传入了 " + totalImageInputs + " 张。");
        }
        if (capability.maxReferenceImages() != null && referenceImages.size() > capability.maxReferenceImages()) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 最多支持 " + capability.maxReferenceImages() + " 张 referenceImageUrls，当前传入了 " + referenceImages.size() + " 张。");
        }
        if (capability.maxReferenceVideos() != null && referenceVideos.size() > capability.maxReferenceVideos()) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 最多支持 " + capability.maxReferenceVideos() + " 个 referenceVideoUrls，当前传入了 " + referenceVideos.size() + " 个。");
        }
        if (capability.maxReferenceAudios() != null && referenceAudios.size() > capability.maxReferenceAudios()) {
            throw new BusinessException("当前视频模型 " + modelLabel(model)
                    + " 最多支持 " + capability.maxReferenceAudios() + " 个 referenceAudioUrls，当前传入了 " + referenceAudios.size() + " 个。");
        }

        if (referenceImageTransportService != null && totalImageInputs > 0) {
            List<String> imageInputs = new ArrayList<>();
            if (hasFirstFrame) imageInputs.add(task.getFirstFrameImageUrl());
            if (hasLastFrame) imageInputs.add(task.getLastFrameImageUrl());
            imageInputs.addAll(referenceImages);
            referenceImageTransportService.validateInputs(model, config, imageInputs);
        }
    }

    public String describeImageCapability(AiModel model) {
        if (model == null) {
            return "当前未配置默认图片模型。";
        }
        ImageModelCapability capability = resolveImageCapability(model);
        StringBuilder sb = new StringBuilder("当前默认图片模型：").append(modelLabel(model));

        // 推荐尺寸
        if (capability.defaultWidth() != null && capability.defaultHeight() != null) {
            sb.append("；推荐尺寸 ").append(capability.defaultWidth())
                    .append("×").append(capability.defaultHeight());
        }
        if (capability.minPixels() != null && capability.minPixels() > 0) {
            sb.append("（最低 ").append(capability.minPixels()).append(" 像素）");
        }

        // 参考图能力
        if (!capability.supportsReferenceImages()) {
            sb.append("；不支持参考图，仅支持文生图。");
        } else {
            String limitText = capability.maxReferenceImages() != null && capability.maxReferenceImages() > 0
                    ? "，最多 " + capability.maxReferenceImages() + " 张" : "";
            sb.append("；支持参考图").append(limitText)
                    .append("；传递模式：").append(referenceImageTransportText(capability.referenceImageInputFormats()));
        }
        sb.append("。");
        return sb.toString();
    }

    public JSONObject buildImageCapabilitySnapshot(AiModel model) {
        if (model == null) {
            return JSONUtil.createObj()
                    .set("configured", false)
                    .set("summary", "当前未配置默认图片模型。");
        }

        AiModelMetadata metadata = aiModelMetadataResolver.resolve(model);
        String platform = metadata.platform();
        JSONObject config = getMergedModelConfig(model);
        ImageModelCapability capability = resolveImageCapability(model, platform);

        return JSONUtil.createObj()
                .set("configured", true)
                .set("modelType", "image")
                .set("modelId", model.getId())
                .set("modelName", modelLabel(model))
                .set("modelCode", model.getCode())
                .set("capabilityPresetCode", model.getCapabilityPresetCode())
                .set("modelProtocol", metadata.modelProtocol())
                .set("platform", platform)
                .set("supportsReferenceImages", capability.supportsReferenceImages())
                .set("minReferenceImages", capability.minReferenceImages())
                .set("maxReferenceImages", capability.maxReferenceImages())
                .set("referenceImageInputFormats", capability.referenceImageInputFormats())
                .set("supportsReferenceImageUrlInput", capability.supportsReferenceImageUrlInput())
                .set("supportsReferenceImageBase64Input", capability.supportsReferenceImageBase64Input())
                .set("defaultWidth", capability.defaultWidth())
                .set("defaultHeight", capability.defaultHeight())
                .set("minPixels", capability.minPixels())
                .set("maxPixels", capability.maxPixels())
                .set("supportedSizes", capability.supportedSizes())
                .set("supportedAspectRatios", capability.supportedAspectRatios())
                .set("asyncMode", Boolean.TRUE.equals(getBoolean(config,
                    "asyncMode", "useAsyncMode", "asyncTaskMode", "enableAsyncTask", "asyncEnabled")))
                .set("summary", describeImageCapability(model));
    }

    public String describeVideoCapability(AiModel model) {
        if (model == null) {
            return "当前未配置默认视频模型。";
        }

        VideoModelCapability capability = resolveVideoCapability(model);
        List<String> parts = new ArrayList<>();
        parts.add("当前默认视频模型：" + modelLabel(model));
        parts.add("首帧图：" + yesNo(capability.supportsFirstFrame()));
        parts.add("尾帧图：" + yesNo(capability.supportsLastFrame()));
        parts.add("参考图：" + referenceSupportText(capability.supportsReferenceImages(), capability.maxReferenceImages(), "张"));
        if (capability.supportsFirstFrame() || capability.supportsLastFrame()
                || capability.supportsReferenceImages()) {
            parts.add("图片传递模式：" + referenceImageTransportText(capability.referenceImageInputFormats()));
        }
        parts.add("参考视频：" + referenceSupportText(capability.supportsReferenceVideos(), capability.maxReferenceVideos(), "个"));
        parts.add("参考音频：" + referenceSupportText(capability.supportsReferenceAudios(), capability.maxReferenceAudios(), "个"));
        if (capability.minImageInputs() > 0) {
            parts.add("至少需要 " + capability.minImageInputs() + " 张图片输入");
        }
        if (capability.exclusiveInputModes()) {
            parts.add("首帧/尾帧与多模态参考互斥（只能选一种模式）");
        }
        if (capability.defaultDuration() != null) {
            parts.add("默认时长 " + capability.defaultDuration() + " 秒");
        }
        if (!capability.supportedAspectRatios().isEmpty()) {
            parts.add("支持比例：" + String.join("、", capability.supportedAspectRatios()));
        }
        return String.join("；", parts) + "。";
    }

    public JSONObject buildVideoCapabilitySnapshot(AiModel model) {
        if (model == null) {
            return JSONUtil.createObj()
                    .set("configured", false)
                    .set("summary", "当前未配置默认视频模型。");
        }

        AiModelMetadata metadata = aiModelMetadataResolver.resolve(model);
        String platform = metadata.platform();
        JSONObject config = getMergedModelConfig(model);
        VideoModelCapability capability = resolveVideoCapability(model, platform);

        return JSONUtil.createObj()
                .set("configured", true)
                .set("modelType", "video")
                .set("modelId", model.getId())
                .set("modelName", modelLabel(model))
                .set("modelCode", model.getCode())
                .set("capabilityPresetCode", model.getCapabilityPresetCode())
                .set("modelProtocol", metadata.modelProtocol())
                .set("platform", platform)
                .set("supportsFirstFrame", capability.supportsFirstFrame())
                .set("supportsLastFrame", capability.supportsLastFrame())
                .set("supportsReferenceImages", capability.supportsReferenceImages())
                .set("supportsReferenceVideos", capability.supportsReferenceVideos())
                .set("supportsReferenceAudios", capability.supportsReferenceAudios())
                .set("referenceImageInputFormats", capability.referenceImageInputFormats())
                .set("supportsReferenceImageUrlInput", capability.supportsReferenceImageUrlInput())
                .set("supportsReferenceImageBase64Input", capability.supportsReferenceImageBase64Input())
                .set("exclusiveInputModes", capability.exclusiveInputModes())
                .set("referenceAudioRequiresVisualInput", capability.referenceAudioRequiresVisualInput())
                .set("supportCameraFixed", capability.supportCameraFixed())
                .set("minImageInputs", capability.minImageInputs())
                .set("maxImageInputs", capability.maxImageInputs())
                .set("maxReferenceImages", capability.maxReferenceImages())
                .set("maxReferenceVideos", capability.maxReferenceVideos())
                .set("maxReferenceAudios", capability.maxReferenceAudios())
                .set("supportedAspectRatios", capability.supportedAspectRatios())
                .set("supportedResolutions", capability.supportedResolutions())
                .set("minDuration", capability.minDuration())
                .set("maxDuration", capability.maxDuration())
                .set("defaultDuration", capability.defaultDuration())
                .set("summary", describeVideoCapability(model));
    }

    public JSONObject getMergedModelConfig(AiModel model) {
        JSONObject merged = new JSONObject();
        if (model != null && modelPresetService != null && StrUtil.isNotBlank(model.getCapabilityPresetCode())) {
            mergeConfig(merged, parseConfig(modelPresetService.getPresetConfig(model.getCapabilityPresetCode())));
        }
        if (model != null) {
            mergeConfig(merged, parseConfig(model.getConfig()));
        }
        return merged;
    }

    public String resolveModelPlatform(AiModel model) {
        return aiModelMetadataResolver.resolvePlatform(model);
    }

    private JSONObject parseConfig(String configJson) {
        if (StrUtil.isBlank(configJson)) {
            return new JSONObject();
        }
        try {
            return JSONUtil.parseObj(configJson);
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    private void mergeConfig(JSONObject target, JSONObject source) {
        if (target == null || source == null || source.isEmpty()) {
            return;
        }
        for (String key : source.keySet()) {
            target.set(key, source.get(key));
        }
    }

    private String modelLabel(AiModel model) {
        if (model == null) {
            return "未命名模型";
        }
        return StrUtil.blankToDefault(model.getName(), model.getCode());
    }

    private Boolean getBoolean(JSONObject config, String... keys) {
        for (String key : keys) {
            if (!config.containsKey(key)) {
                continue;
            }
            Object value = config.get(key);
            if (value instanceof Boolean bool) {
                return bool;
            }
            if (value != null) {
                String text = value.toString().trim();
                if ("true".equalsIgnoreCase(text) || "1".equals(text) || "yes".equalsIgnoreCase(text)) {
                    return true;
                }
                if ("false".equalsIgnoreCase(text) || "0".equals(text) || "no".equalsIgnoreCase(text)) {
                    return false;
                }
            }
        }
        return null;
    }

    private Integer getInteger(JSONObject config, String... keys) {
        for (String key : keys) {
            if (!config.containsKey(key)) {
                continue;
            }
            try {
                return config.getInt(key);
            } catch (Exception ignored) {
                Object value = config.get(key);
                if (value != null) {
                    try {
                        return Integer.parseInt(value.toString());
                    } catch (NumberFormatException ignoredAgain) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private List<String> getStringList(JSONObject config, String key) {
        if (config == null || StrUtil.isBlank(key) || !config.containsKey(key)) {
            return List.of();
        }
        Object value = config.get(key);
        if (value instanceof JSONArray array) {
            return array.toList(String.class).stream()
                    .filter(StrUtil::isNotBlank)
                    .map(String::trim)
                    .toList();
        }
        if (value instanceof List<?> list) {
            return list.stream()
                    .map(item -> item == null ? null : item.toString())
                    .filter(StrUtil::isNotBlank)
                    .map(String::trim)
                    .toList();
        }
        if (value != null) {
            String text = value.toString().trim();
            return StrUtil.isBlank(text) ? List.of() : List.of(text);
        }
        return List.of();
    }

    private JSONObject copyJsonObject(JSONObject config, String key) {
        if (config == null || StrUtil.isBlank(key) || !config.containsKey(key)) {
            return null;
        }
        Object value = config.get(key);
        if (value instanceof JSONObject jsonObject) {
            return JSONUtil.parseObj(jsonObject);
        }
        if (value != null) {
            try {
                return JSONUtil.parseObj(value);
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    private List<String> parseJsonUrls(String json, String fieldName) {
        if (StrUtil.isBlank(json)) {
            return List.of();
        }
        try {
            JSONArray array = JSONUtil.parseArray(json);
            return array.toList(String.class).stream()
                    .filter(StrUtil::isNotBlank)
                    .map(String::trim)
                    .toList();
        } catch (Exception ignored) {
            throw new BusinessException(fieldName + " 必须是合法的 URL JSON 数组");
        }
    }

    private boolean containsInputFormat(List<String> inputFormats, String... expectedFormats) {
        for (String inputFormat : inputFormats) {
            for (String expectedFormat : expectedFormats) {
                if (expectedFormat.equalsIgnoreCase(StrUtil.trim(inputFormat))) {
                    return true;
                }
            }
        }
        return false;
    }

    private List<String> normalizeReferenceImageInputFormats(JSONObject config) {
        List<String> normalized = new ArrayList<>();
        for (String format : getStringList(config, "referenceImageInputFormats")) {
            String value = StrUtil.blankToDefault(format, "").trim().toLowerCase(Locale.ROOT);
            if ("base64".equals(value) || "data-uri".equals(value)) {
                value = "data_uri";
            }
            if (("url".equals(value) || "data_uri".equals(value)) && !normalized.contains(value)) {
                normalized.add(value);
            }
        }
        if (Boolean.TRUE.equals(getBoolean(config, "supportDataUriInput"))
                && !normalized.contains("data_uri")) {
            normalized.add("data_uri");
        }
        return List.copyOf(normalized);
    }

    private String yesNo(boolean value) {
        return value ? "支持" : "不支持";
    }

    private String referenceSupportText(boolean supported, Integer maxCount, String unit) {
        if (!supported) {
            return "不支持";
        }
        if (maxCount != null && maxCount > 0) {
            return "支持，最多 " + maxCount + unit;
        }
        return "支持";
    }

    private String referenceImageTransportText(List<String> formats) {
        if (formats == null || formats.isEmpty()) return "未配置";
        List<String> labels = formats.stream()
                .map(format -> "url".equalsIgnoreCase(format) ? "URL"
                        : "data_uri".equalsIgnoreCase(format) || "base64".equalsIgnoreCase(format)
                        ? "base64/Data URI" : format)
                .distinct()
                .toList();
        return String.join("、", labels);
    }

    public record ImageModelCapability(boolean supportsReferenceImages,
                                       int minReferenceImages,
                                       Integer maxReferenceImages,
                                       List<String> referenceImageInputFormats,
                                       boolean supportsReferenceImageUrlInput,
                                       boolean supportsReferenceImageBase64Input,
                                       Integer defaultWidth,
                                       Integer defaultHeight,
                                       Integer minPixels,
                                       Integer maxPixels,
                                       List<String> supportedSizes,
                                       List<String> supportedAspectRatios) {
    }

    public record VideoModelCapability(boolean supportsFirstFrame,
                                       boolean supportsLastFrame,
                                       boolean supportsReferenceImages,
                                       boolean supportsReferenceVideos,
                                       boolean supportsReferenceAudios,
                                       List<String> referenceImageInputFormats,
                                       boolean supportsReferenceImageUrlInput,
                                       boolean supportsReferenceImageBase64Input,
                                       int minImageInputs,
                                       Integer maxImageInputs,
                                       Integer maxReferenceImages,
                                       Integer maxReferenceVideos,
                                       Integer maxReferenceAudios,
                                       boolean exclusiveInputModes,
                                       boolean referenceAudioRequiresVisualInput,
                                       boolean supportCameraFixed,
                                       List<String> supportedAspectRatios,
                                       List<String> supportedResolutions,
                                       Integer minDuration,
                                       Integer maxDuration,
                                       Integer defaultDuration) {
    }
}
