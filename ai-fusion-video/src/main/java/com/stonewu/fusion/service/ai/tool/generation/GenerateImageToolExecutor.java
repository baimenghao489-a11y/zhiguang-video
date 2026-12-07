package com.stonewu.fusion.service.ai.tool.generation;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.entity.ai.AiModel;
import com.stonewu.fusion.entity.asset.Asset;
import com.stonewu.fusion.entity.asset.AssetItem;
import com.stonewu.fusion.entity.generation.ImageItem;
import com.stonewu.fusion.entity.generation.ImageTask;
import com.stonewu.fusion.service.ai.AiModelService;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.ai.ToolExecutor;
import com.stonewu.fusion.service.asset.AssetService;
import com.stonewu.fusion.service.generation.GenerationModelCapabilityService;
import com.stonewu.fusion.service.generation.image.ImageGenerationService;
import com.stonewu.fusion.service.generation.image.consumer.ImageGenerationConsumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * AI 生图工具（generate_image）
 * <p>
 * 职责：解析参数 → 构建 ImageTask → 提交到队列并按需等待结果。
 * <p>
 * 排队、并发控制、策略路由等全部由 {@link ImageGenerationConsumer} 统一处理，
 * 本工具通过 {@link ImageGenerationConsumer#submitAndWait} / {@link ImageGenerationConsumer#submitTask} 复用其完整流程。
 * <p>
 * 两种模式：
 * <ul>
 *   <li>waitForCompletion=true（默认）：同步等待，拿到 imageUrl 后返回，适用于单张即时出图；</li>
 *   <li>waitForCompletion=false：提交即返回，由消费者按模型并发上限并行执行，成功后按
 *       bizOwnerType/bizOwnerId 自动挂载到业务目标（当前支持 asset_item）。批量生图必须用此模式，
 *       否则每轮同步等待会把整批任务拖成串行，队列并发上限形同虚设。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class GenerateImageToolExecutor implements ToolExecutor {

    /** 模型类型常量：图片生成 */
    private static final int MODEL_TYPE_IMAGE = 2;

    /** 同步等待超时时间（30 分钟） */
    private static final long WAIT_TIMEOUT_MS = 30 * 60 * 1000L;

    /** 业务归属类型：子资产 */
    private static final String BIZ_OWNER_ASSET_ITEM = "asset_item";

    private final AiModelService aiModelService;
    private final ImageGenerationService imageGenerationService;
    private final ImageGenerationConsumer imageGenerationConsumer;
    private final GenerationModelCapabilityService generationModelCapabilityService;
    private final AssetService assetService;

    @Override
    public String getToolName() {
        return "generate_image";
    }

    @Override
    public String getDisplayName() {
        return "AI 生成图片";
    }

    @Override
    public String getToolDescription() {
        return """
                生成AI图片。此工具仅负责生图，不会自动保存到资产库。

                适用场景：
                1. 为角色生成立绘：根据角色的外貌、性格描述生成设定图
                2. 为分镜生成画面：根据分镜的场景、内容描述生成画面图
                3. 生成场景图、道具图等创意素材

                重要提示：
                - 【资产生图必读】为一个子资产生图时，传入 assetItemId（子资产ID）并使用同步等待（waitForCompletion=true 或省略）：每个子 Agent 只处理一个子资产，父 Agent 并行派发多个子 Agent，同步等待不会串行，且能拿到真实生成结果（imageUrl/失败原因），最终报告才准确。完成后图片自动写回该子资产，无需再调用 update_asset_image
                - 仅在用户明确要求「先提交不等结果」时才传 waitForCompletion=false：任务提交后立即返回，但此时拿不到真实结果
                - 同步模式下，生成完成后如需将图片保存到角色/场景/道具等资产中，请使用 update_asset_image 工具
                - 提示词要详细具体，包含画面的主体、风格、视角等信息
                - 可以使用中文提示词，系统会自动处理
                - 如果你打算传 imageUrls，或不确定当前默认模型是否支持参考图，请先调用 get_generation_model_capabilities
                
                %s
                """.formatted(describeCurrentModelCapability());
    }

    @Override
    public String getParametersSchema() {
            AiModel model = resolvePreferredModelOrNull();
            GenerationModelCapabilityService.ImageModelCapability capability = model != null
                ? generationModelCapabilityService.resolveImageCapability(model)
                : null;
            String imageUrlDescription = capability != null && !capability.supportsReferenceImages()
                ? "当前默认模型不支持参考图，请不要传该字段"
                : "参考图片 URL 列表（用于图生图，文生图时不传）";

            // 从模型配置读取推荐尺寸，用于提示 LLM
            int recommendedWidth = 2048;
            int recommendedHeight = 2048;
            String sizeSuffix = "建议不传，使用模型默认尺寸";
            if (model != null && model.getConfig() != null) {
                try {
                    cn.hutool.json.JSONObject config = cn.hutool.json.JSONUtil.parseObj(model.getConfig());
                    Integer dw = config.getInt("defaultWidth");
                    Integer dh = config.getInt("defaultHeight");
                    if (dw != null && dw > 0) recommendedWidth = dw;
                    if (dh != null && dh > 0) recommendedHeight = dh;
                    sizeSuffix = "当前默认模型推荐尺寸 " + recommendedWidth + "×" + recommendedHeight
                            + "，不传则使用默认值；传入的尺寸如低于模型最低像素要求会自动等比放大";
                } catch (Exception ignored) {
                    // config 解析失败，使用默认描述
                }
            }

            return JSONUtil.createObj()
                .set("type", "object")
                .set("properties", JSONUtil.createObj()
                    .set("prompt", JSONUtil.createObj()
                        .set("type", "string")
                        .set("description", "图片生成提示词（英文效果更佳）"))
                    .set("negativePrompt", JSONUtil.createObj()
                        .set("type", "string")
                        .set("description", "反向提示词，描述不希望出现的内容"))
                    .set("width", JSONUtil.createObj()
                        .set("type", "number")
                        .set("description", "图片宽度。" + sizeSuffix))
                    .set("height", JSONUtil.createObj()
                        .set("type", "number")
                        .set("description", "图片高度。" + sizeSuffix))
                    .set("style", JSONUtil.createObj()
                        .set("type", "string")
                        .set("description", "风格（如 realistic, anime, watercolor 等）"))
                    .set("imageUrls", JSONUtil.createObj()
                        .set("type", "array")
                        .set("items", JSONUtil.createObj().set("type", "string"))
                        .set("description", imageUrlDescription))
                    .set("assetItemId", JSONUtil.createObj()
                        .set("type", "integer")
                        .set("description", "子资产ID。传入后生成完成时系统自动把图片写回该子资产的 imageUrl，无需再调用 update_asset_image"))
                    .set("waitForCompletion", JSONUtil.createObj()
                        .set("type", "boolean")
                        .set("description", "是否同步等待生成完成（默认 true，推荐）：返回真实生成结果（imageUrl 或失败原因）。仅当用户明确要「只提交稍后看」时传 false：立即返回已提交，拿不到真实结果")))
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

            int width = params.getInt("width", 0);
            int height = params.getInt("height", 0);

            boolean waitForCompletion = params.getBool("waitForCompletion", true);
            Long assetItemId = null;
            Object rawAssetItemId = params.get("assetItemId");
            if (rawAssetItemId != null && StrUtil.isNotBlank(rawAssetItemId.toString())) {
                try {
                    assetItemId = Long.valueOf(rawAssetItemId.toString().trim());
                } catch (NumberFormatException e) {
                    return errorResult("assetItemId 必须是数字");
                }
            }

            // 参考图片（图生图）
            String refImageUrls = null;
            if (params.containsKey("imageUrls")) {
                List<String> imageUrls = params.getJSONArray("imageUrls").toList(String.class);
                if (!imageUrls.isEmpty()) {
                    refImageUrls = JSONUtil.toJsonStr(imageUrls);
                }
            }

                AiModel model = resolvePreferredModel();

            // 归属补全：资产挂载的任务补 projectId（子资产只有 assetId，需经主资产取）。
            // 不补的话 afv_image_task.project_id 为 NULL，任务中心/生成任务列表按项目过滤时查不到这些任务。
            Long taskProjectId = null;
            if (assetItemId != null) {
                try {
                    AssetItem assetItem = assetService.getItemById(assetItemId);
                    if (assetItem != null && assetItem.getAssetId() != null) {
                        Asset asset = assetService.getById(assetItem.getAssetId());
                        if (asset != null) {
                            taskProjectId = asset.getProjectId();
                        }
                    }
                } catch (Exception e) {
                    log.warn("[generate_image] 资产归属读取失败，任务缺少 projectId: assetItemId={}, error={}",
                            assetItemId, e.getMessage());
                }
            }

            // 构建生图任务
            ImageTask task = ImageTask.builder()
                    .prompt(prompt)
                    .width(width > 0 ? width : null)
                    .height(height > 0 ? height : null)
                    .refImageUrls(refImageUrls)
                    .modelId(model.getId())
                    .count(1)
                    .userId(context.getUserId())
                    .projectId(taskProjectId)
                    .bizOwnerType(assetItemId != null ? BIZ_OWNER_ASSET_ITEM : null)
                    .bizOwnerId(assetItemId)
                    .build();

                generationModelCapabilityService.validateImageTask(model, task);

                log.info("[generate_image] 提交生图任务: prompt={}, size={}x{}, modelId={}, modelCode={}, 参考图: {}, assetItemId={}, wait={}",
                    prompt, width, height, model.getId(), model.getCode(), refImageUrls != null ? "有" : "无",
                    assetItemId, waitForCompletion);

            // 异步模式：提交即返回，由消费者并行执行并在成功后自动挂载到业务目标
            if (!waitForCompletion) {
                String taskId = imageGenerationConsumer.submitTask(task);
                return JSONUtil.createObj()
                        .set("status", "submitted")
                        .set("imageTaskId", taskId)
                        .set("assetItemId", assetItemId)
                        .set("message", assetItemId != null
                                ? "已提交，生成完成后系统会自动把图片写入该子资产，无需再调用 update_asset_image"
                                : "已提交，生成完成后可在图片任务列表中查看")
                        .toString();
            }

            // 提交到队列并同步等待结果
            ImageTask completed = imageGenerationConsumer.submitAndWait(task, WAIT_TIMEOUT_MS);

            // 从完成的任务中获取生成的图片 URL
            List<ImageItem> items = imageGenerationService.listItems(completed.getId());
            String imageUrl = items.stream()
                    .filter(item -> StrUtil.isNotBlank(item.getImageUrl()))
                    .map(ImageItem::getImageUrl)
                    .findFirst()
                    .orElse(null);

            if (imageUrl == null) {
                return errorResult("生成完成但未获取到图片 URL");
            }

            log.info("[generate_image] 生成成功: url={}", imageUrl);

            return JSONUtil.createObj()
                    .set("status", "success")
                    .set("imageUrl", imageUrl)
                    .set("prompt", prompt)
                    .toString();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return errorResult("生成任务被中断");
        } catch (Exception e) {
            log.error("[generate_image] 生成图片失败", e);
            return errorResult("生成失败: " + e.getMessage());
        }
    }

    /**
     * 获取默认图片生成模型的 ID
     */
    private AiModel resolvePreferredModel() {
        AiModel defaultModel = aiModelService.getDefaultByType(MODEL_TYPE_IMAGE);
        if (defaultModel != null) {
            return defaultModel;
        }
        List<AiModel> imageModels = aiModelService.getListByType(MODEL_TYPE_IMAGE);
        if (!imageModels.isEmpty()) {
            return imageModels.get(0);
        }
        throw new IllegalStateException("未配置可用的图片生成模型");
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
        return generationModelCapabilityService.describeImageCapability(model);
    }

    private String errorResult(String message) {
        return JSONUtil.createObj().set("status", "error").set("message", message).toString();
    }
}
