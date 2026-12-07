package com.stonewu.fusion.service.ai.tool.asset;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.entity.asset.AssetItem;
import com.stonewu.fusion.entity.generation.ImageTask;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.asset.AssetService;
import com.stonewu.fusion.service.generation.image.ImageGenerationService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * wait_asset_images 阶段屏障的单测。
 * <p>
 * 异步生图后主 Agent 拿不到 imageUrl，只能靠这个工具判断「这批初始图是否可以进入衍生图阶段」，
 * 因此「已出图」「任务失败」「仍未出图」三种判定必须准确，否则要么白等要么丢参考图。
 */
class WaitAssetImagesToolExecutorTests {

    private final AssetService assetService = mock(AssetService.class);
    private final ImageGenerationService imageGenerationService = mock(ImageGenerationService.class);

    private WaitAssetImagesToolExecutor newExecutor() {
        return new WaitAssetImagesToolExecutor(assetService, imageGenerationService);
    }

    @Test
    void returnsSuccessWhenAllItemsHaveImages() {
        when(assetService.getItemById(31L)).thenReturn(AssetItem.builder().id(31L).imageUrl("https://x/31.png").build());
        when(assetService.getItemById(32L)).thenReturn(AssetItem.builder().id(32L).imageUrl("https://x/32.png").build());

        String result = newExecutor().execute("{\"itemIds\":[31,32]}", mock(ToolExecutionContext.class));

        JSONObject json = JSONUtil.parseObj(result);
        assertThat(json.getStr("status")).isEqualTo("success");
        assertThat(json.getJSONArray("done").toList(Long.class)).containsExactly(31L, 32L);
        assertThat(json.getJSONArray("failed")).isEmpty();
    }

    @Test
    void reportsFailedItemsInsteadOfWaitingForever() {
        when(assetService.getItemById(31L)).thenReturn(AssetItem.builder().id(31L).imageUrl("https://x/31.png").build());
        // 32 号没图，且对应生图任务已失败
        when(assetService.getItemById(32L)).thenReturn(AssetItem.builder().id(32L).build());
        when(imageGenerationService.listByBizOwner(eq("asset_item"), eq(32L)))
                .thenReturn(List.of(ImageTask.builder().id(9L).status(3).errorMsg("内容审核未通过").build()));

        String result = newExecutor().execute("{\"itemIds\":[31,32]}", mock(ToolExecutionContext.class));

        JSONObject json = JSONUtil.parseObj(result);
        assertThat(json.getStr("status")).isEqualTo("partial");
        assertThat(json.getJSONArray("done").toList(Long.class)).containsExactly(31L);
        assertThat(json.getJSONArray("failed").getJSONObject(0).getStr("error")).isEqualTo("内容审核未通过");
    }

    @Test
    void returnsTimeoutWithPendingItems() {
        when(assetService.getItemById(anyLong())).thenReturn(AssetItem.builder().id(31L).build());
        when(imageGenerationService.listByBizOwner(eq("asset_item"), anyLong())).thenReturn(List.of());

        String result = newExecutor().execute("{\"itemIds\":[31],\"timeoutSeconds\":1}",
                mock(ToolExecutionContext.class));

        JSONObject json = JSONUtil.parseObj(result);
        assertThat(json.getStr("status")).isEqualTo("timeout");
        assertThat(json.getJSONArray("pending").toList(Long.class)).containsExactly(31L);
    }

    @Test
    void doesNotShortCircuitWhenItemStillHasOldImageDuringRegeneration() {
        // 强制重生成：子资产本来就挂着旧图，但本次任务还在生成中 → 屏障必须继续等，
        // 否则衍生图会拿旧初始图当参考（冒烟测试跑出来的真实缺陷）
        when(assetService.getItemById(31L)).thenReturn(AssetItem.builder().id(31L).imageUrl("https://x/old.png").build());
        when(imageGenerationService.listByBizOwner(eq("asset_item"), eq(31L)))
                .thenReturn(List.of(ImageTask.builder().id(11L).status(1).build()));

        String result = newExecutor().execute("{\"itemIds\":[31],\"timeoutSeconds\":1}",
                mock(ToolExecutionContext.class));

        JSONObject json = JSONUtil.parseObj(result);
        assertThat(json.getStr("status")).isEqualTo("timeout");
        assertThat(json.getJSONArray("done")).isEmpty();
        assertThat(json.getJSONArray("pending").toList(Long.class)).containsExactly(31L);
    }

    @Test
    void treatsCompletedTaskWithImageAsDone() {
        when(assetService.getItemById(31L)).thenReturn(AssetItem.builder().id(31L).imageUrl("https://x/new.png").build());
        when(imageGenerationService.listByBizOwner(eq("asset_item"), eq(31L)))
                .thenReturn(List.of(ImageTask.builder().id(11L).status(2).build()));

        String result = newExecutor().execute("{\"itemIds\":[31]}", mock(ToolExecutionContext.class));

        JSONObject json = JSONUtil.parseObj(result);
        assertThat(json.getStr("status")).isEqualTo("success");
        assertThat(json.getJSONArray("done").toList(Long.class)).containsExactly(31L);
    }

    @Test
    void rejectsMissingItemIds() {
        String result = newExecutor().execute("{}", mock(ToolExecutionContext.class));
        assertThat(JSONUtil.parseObj(result).getStr("status")).isEqualTo("error");
    }
}
