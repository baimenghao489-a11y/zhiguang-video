package com.stonewu.fusion.service.ai.tool.asset;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.entity.asset.AssetItem;
import com.stonewu.fusion.entity.generation.ImageTask;
import com.stonewu.fusion.service.asset.AssetService;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.ai.ToolExecutor;
import com.stonewu.fusion.service.generation.image.ImageGenerationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 等待子资产图片生成完成（wait_asset_images）
 * <p>
 * 配合 {@code generate_image(waitForCompletion=false)} 使用：批量生图改为异步提交后，
 * 主 Agent 会在提交后立即返回，无法再从工具返回值拿到 imageUrl。衍生图（三视图/变体）
 * 必须以初始图作为参考，因此需要一个确定性的「阶段完成」屏障。
 * <p>
 * 本工具按 itemId 查询该子资产**最近一次生图任务**的状态来判断是否完成：
 * 任务已完成且 imageUrl 已回填才算 done，任务失败则立即报 failed，仍在排队/生成中继续等。
 * <p>
 * ⚠️ 不能只判断「子资产有没有 imageUrl」：强制重生成（子资产本来就有图）时旧图会让屏障
 * 瞬间穿透，派生图就会拿旧初始图当参考。这一点是冒烟测试跑出来的，不是看代码能发现的。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WaitAssetImagesToolExecutor implements ToolExecutor {

    /** 业务归属类型：子资产（与 ImageGenerationConsumer 保持一致） */
    private static final String BIZ_OWNER_ASSET_ITEM = "asset_item";

    /** 任务状态：失败 */
    private static final int TASK_STATUS_FAILED = 3;

    /** 任务状态：已完成 */
    private static final int TASK_STATUS_COMPLETED = 2;

    /** 默认最长等待时间（秒） */
    private static final int DEFAULT_TIMEOUT_SECONDS = 600;

    /** 轮询间隔（毫秒） */
    private static final long POLL_INTERVAL_MS = 2000L;

    private final AssetService assetService;
    private final ImageGenerationService imageGenerationService;

    @Override
    public String getToolName() {
        return "wait_asset_images";
    }

    @Override
    public String getDisplayName() {
        return "等待子资产图片生成完成";
    }

    @Override
    public String getToolDescription() {
        return """
                等待指定的子资产图片生成完成。传入 submit 阶段拿到的 itemId 列表，工具会阻塞直到这些子资产的 imageUrl 全部回填，或存在失败、或达到超时。

                适用场景：
                - 批量生图改用异步提交（generate_image 传 waitForCompletion=false）后，需要在生成衍生图（三视图、变体）之前，确保初始图已经生成完毕
                - 提交后想确认某批子资产是否都已出图

                返回内容：
                - done：已出图的子资产ID
                - failed：任务失败的子资产及错误原因
                - pending：超时仍未出图的子资产ID（可稍后再次调用本工具继续等待，或对这些子资产重新提交生成）
                """;
    }

    @Override
    public String getParametersSchema() {
        return JSONUtil.createObj()
                .set("type", "object")
                .set("properties", JSONUtil.createObj()
                        .set("itemIds", JSONUtil.createObj()
                                .set("type", "array")
                                .set("items", JSONUtil.createObj().set("type", "integer"))
                                .set("description", "要等待的子资产ID列表"))
                        .set("timeoutSeconds", JSONUtil.createObj()
                                .set("type", "integer")
                                .set("description", "最长等待秒数，默认 " + DEFAULT_TIMEOUT_SECONDS)))
                .set("required", JSONUtil.parseArray("[\"itemIds\"]"))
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
            if (!params.containsKey("itemIds")) {
                return errorResult("缺少 itemIds");
            }
            List<Long> itemIds = new ArrayList<>();
            for (Object raw : params.getJSONArray("itemIds")) {
                try {
                    itemIds.add(Long.valueOf(raw.toString().trim()));
                } catch (NumberFormatException e) {
                    return errorResult("itemIds 中存在非数字ID: " + raw);
                }
            }
            if (itemIds.isEmpty()) {
                return errorResult("itemIds 不能为空");
            }

            int timeoutSeconds = params.getInt("timeoutSeconds", DEFAULT_TIMEOUT_SECONDS);
            long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;

            List<Long> done = new ArrayList<>();
            List<JSONObject> failed = new ArrayList<>();

            while (true) {
                done.clear();
                failed.clear();
                for (Long itemId : itemIds) {
                    ItemState state = resolveState(itemId);
                    if (state.done()) {
                        done.add(itemId);
                    } else if (state.error() != null) {
                        failed.add(JSONUtil.createObj().set("itemId", itemId).set("error", state.error()));
                    }
                }

                int settled = done.size() + failed.size();
                if (settled >= itemIds.size()) {
                    return JSONUtil.createObj()
                            .set("status", failed.isEmpty() ? "success" : "partial")
                            .set("done", done)
                            .set("failed", failed)
                            .set("pending", new ArrayList<>())
                            .toString();
                }
                if (System.currentTimeMillis() >= deadline) {
                    List<Long> pending = new ArrayList<>();
                    for (Long itemId : itemIds) {
                        if (!done.contains(itemId)
                                && failed.stream().noneMatch(f -> itemId.equals(f.getLong("itemId")))) {
                            pending.add(itemId);
                        }
                    }
                    log.warn("[wait_asset_images] 等待超时: total={}, done={}, failed={}, pending={}",
                            itemIds.size(), done.size(), failed.size(), pending.size());
                    return JSONUtil.createObj()
                            .set("status", "timeout")
                            .set("done", done)
                            .set("failed", failed)
                            .set("pending", pending)
                            .toString();
                }

                Thread.sleep(POLL_INTERVAL_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return errorResult("等待被中断");
        } catch (Exception e) {
            log.error("[wait_asset_images] 执行失败", e);
            return errorResult("等待失败: " + e.getMessage());
        }
    }

    /**
     * 判定单个子资产是否已出图。
     * <p>
     * 以「最近一次生图任务」为准，imageUrl 仅作为完成态的必要条件：
     * <ul>
     *   <li>无任务记录：回退看 imageUrl（已有图且无需生成，视为已完成）</li>
     *   <li>任务失败：立即报错，不等到超时</li>
     *   <li>任务排队/生成中：继续等，即使子资产上还挂着旧图</li>
     *   <li>任务完成：要求 imageUrl 已回填（回填紧跟在状态更新之后，毫秒级窗口）</li>
     * </ul>
     */
    private ItemState resolveState(Long itemId) {
        ImageTask latest = null;
        try {
            List<ImageTask> tasks = imageGenerationService.listByBizOwner(BIZ_OWNER_ASSET_ITEM, itemId);
            if (!tasks.isEmpty()) {
                latest = tasks.get(0);
            }
        } catch (Exception e) {
            log.warn("[wait_asset_images] 查询任务状态失败: itemId={}", itemId, e);
        }

        if (latest != null && latest.getStatus() != null) {
            int status = latest.getStatus();
            if (status == TASK_STATUS_FAILED) {
                return new ItemState(false, StrUtil.blankToDefault(latest.getErrorMsg(), "生图任务失败"));
            }
            if (status != TASK_STATUS_COMPLETED) {
                // 0-排队中 1-生成中：旧图不算数，必须等这次的结果
                return new ItemState(false, null);
            }
        }

        AssetItem item = assetService.getItemById(itemId);
        if (item != null && StrUtil.isNotBlank(item.getImageUrl())) {
            return new ItemState(true, null);
        }
        return new ItemState(false, null);
    }

    /** 单个子资产的判定结果：done=true 表示已出图；error 非空表示任务失败 */
    private record ItemState(boolean done, String error) {
    }

    private String errorResult(String message) {
        return JSONUtil.createObj().set("status", "error").set("message", message).toString();
    }
}
