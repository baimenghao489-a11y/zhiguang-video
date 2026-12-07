package com.stonewu.fusion.service.generation.image.strategy;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.entity.ai.AiModel;
import com.stonewu.fusion.entity.ai.ApiConfig;
import com.stonewu.fusion.entity.generation.ImageTask;

import java.util.List;

/**
 * 图片生成策略接口
 * <p>
 * 不同平台（火山引擎/OpenAI 兼容/Vertex AI）实现此接口
 */
public interface ImageGenerationStrategy {

    /**
     * 策略名称（对应 ApiConfig.platform 值）
     */
    String getName();

    /**
     * 纯平台 API 调用：生成图片并返回 URL 列表
     * <p>
     * 此方法不涉及数据库操作，可被 AI 工具调用和异步队列共同复用。
     *
     * @param prompt    生图提示词
     * @param modelCode 模型代码（如 doubao-seedream-5-0-260128、dall-e-3）
     * @param width     图片宽度
     * @param height    图片高度
     * @param count     生成数量
     * @param imageUrls 参考图片 URL 列表（图生图时传入，文生图传 null 或空列表）
     * @param apiConfig API 配置（包含密钥、地址等）
     * @return 生成的图片 URL 列表
     */
    List<String> generate(String prompt, String modelCode, int width, int height, int count,
                          List<String> imageUrls, ApiConfig apiConfig);

    /**
     * 使用完整模型配置直接调用平台 API。
     * <p>
     * 需要模型能力预设或自定义高级配置时应使用此重载，避免通过模型代码猜测能力。
     */
    default List<String> generate(String prompt, AiModel model, int width, int height, int count,
                                  List<String> imageUrls, ApiConfig apiConfig) {
        String modelCode = model != null ? model.getCode() : null;
        return generate(prompt, modelCode, width, height, count, imageUrls, apiConfig);
    }

    /**
     * 提交生图任务到平台（含数据库更新）
     *
     * @param task      生图任务
     * @param apiConfig API 配置（包含密钥、地址等）
     * @return 平台任务ID（同步平台可返回自定义标识）
     */
    String submit(ImageTask task, ApiConfig apiConfig);

    /**
     * 轮询平台任务状态（异步平台使用）
     * <p>
     * 同步 API 可在 submit 中直接完成，poll 置空实现即可
     *
     * @param platformTaskId 平台任务ID
     * @param task           生图任务
     * @param apiConfig      API 配置
     */
    void poll(String platformTaskId, ImageTask task, ApiConfig apiConfig);

    /** Cancel a submitted remote task when the platform supports cancellation. */
    default boolean cancel(String platformTaskId, ImageTask task, ApiConfig apiConfig) {
        return false;
    }

    /** Whether result URLs have already been copied into platform-controlled storage. */
    default boolean persistsResults() {
        return false;
    }

    /** 默认兜底尺寸（当模型未配置且任务未指定时使用） */
    int DEFAULT_FALLBACK_WIDTH = 2048;
    /** 默认兜底尺寸（当模型未配置且任务未指定时使用） */
    int DEFAULT_FALLBACK_HEIGHT = 2048;
    /** 默认最低像素数（兼容大多数生图模型，约 1920×1920） */
    int DEFAULT_MIN_PIXELS = 3_686_400;

    /**
     * 从模型配置中解析默认尺寸
     * <p>
     * 优先级：task 指定尺寸 → task resolution 字段 → AiModel.config 的 defaultWidth/defaultHeight
     * → 兜底 2048×2048。
     * <p>
     * 如果最终尺寸不满足模型最低像素要求（minPixels，默认 3,686,400），
     * 会按宽高比等比放大到刚好满足最低像素。
     *
     * @param model AiModel（可为 null）
     * @param task  生图任务
     * @return [width, height]
     */
    default int[] resolveDefaultSize(AiModel model, ImageTask task) {
        int width = (task.getWidth() != null && task.getWidth() > 0) ? task.getWidth() : 0;
        int height = (task.getHeight() != null && task.getHeight() > 0) ? task.getHeight() : 0;

        // 从 resolution 字段解析（格式如 "2048x2048"）
        if ((width <= 0 || height <= 0) && StrUtil.isNotBlank(task.getResolution())) {
            try {
                String[] parts = task.getResolution().trim().toLowerCase().split("[x×*]");
                if (parts.length == 2) {
                    int w = Integer.parseInt(parts[0].trim());
                    int h = Integer.parseInt(parts[1].trim());
                    if (w > 0 && h > 0) {
                        if (width <= 0) width = w;
                        if (height <= 0) height = h;
                    }
                }
            } catch (Exception ignored) {
                // resolution 解析失败，继续走后续逻辑
            }
        }

        // 从模型 config 读取默认值和像素限制
        int minPixels = DEFAULT_MIN_PIXELS;
        Integer maxPixels = null;
        if (model != null && StrUtil.isNotBlank(model.getConfig())) {
            try {
                JSONObject config = JSONUtil.parseObj(model.getConfig());
                if (width <= 0) {
                    width = config.getInt("defaultWidth", 0);
                }
                if (height <= 0) {
                    height = config.getInt("defaultHeight", 0);
                }
                // 模型可自定义最低像素要求
                Integer modelMinPixels = config.getInt("minPixels");
                if (modelMinPixels != null && modelMinPixels > 0) {
                    minPixels = modelMinPixels;
                }
                // 模型可自定义最高像素限制
                Integer modelMaxPixels = config.getInt("maxPixels");
                if (modelMaxPixels != null && modelMaxPixels > 0) {
                    maxPixels = modelMaxPixels;
                }
            } catch (Exception ignored) {
                // config JSON 解析失败，使用兜底值
            }
        }

        // 最终兜底
        if (width <= 0) width = DEFAULT_FALLBACK_WIDTH;
        if (height <= 0) height = DEFAULT_FALLBACK_HEIGHT;

        long pixels = (long) width * height;

        // 最低像素校验：不满足则等比放大
        if (pixels < minPixels) {
            double scale = Math.sqrt((double) minPixels / pixels);
            // 向上取整到 8 的倍数（大多数生图模型要求尺寸是 8 的倍数）
            int newWidth = (int) Math.ceil(width * scale / 8.0) * 8;
            int newHeight = (int) Math.ceil(height * scale / 8.0) * 8;
            // 再次确认放大后像素达标（取整可能有误差）
            while ((long) newWidth * newHeight < minPixels) {
                newWidth += 8;
                newHeight += 8;
            }
            width = newWidth;
            height = newHeight;
            pixels = (long) width * height;
        }

        // 最高像素校验：超出则等比缩小
        if (maxPixels != null && pixels > maxPixels) {
            double scale = Math.sqrt((double) maxPixels / pixels);
            // 向下取整到 8 的倍数
            int newWidth = (int) Math.floor(width * scale / 8.0) * 8;
            int newHeight = (int) Math.floor(height * scale / 8.0) * 8;
            // 保证至少 64（避免极端情况缩小到 0）
            newWidth = Math.max(newWidth, 64);
            newHeight = Math.max(newHeight, 64);
            // 再次确认缩小后不超限（取整可能有误差）
            while ((long) newWidth * newHeight > maxPixels && newWidth > 64 && newHeight > 64) {
                newWidth -= 8;
                newHeight -= 8;
            }
            width = newWidth;
            height = newHeight;
        }

        return new int[]{width, height};
    }

    /**
     * 从 ImageTask.refImageUrls JSON 字段解析参考图 URL 列表
     *
     * @param refImageUrls JSON 数组字符串，如 ["url1","url2"]，可为 null
     * @return URL 列表，无参考图时返回 null
     */
    default List<String> parseRefImageUrls(String refImageUrls) {
        if (StrUtil.isBlank(refImageUrls)) {
            return null;
        }
        try {
            List<String> urls = JSONUtil.parseArray(refImageUrls).toList(String.class);
            return urls.isEmpty() ? null : urls;
        } catch (Exception e) {
            return null;
        }
    }
}

