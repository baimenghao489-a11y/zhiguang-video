package com.stonewu.fusion.service.ai.tool.generation;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.entity.ai.AiModel;
import com.stonewu.fusion.entity.generation.ImageTask;
import com.stonewu.fusion.service.ai.AiModelService;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.generation.GenerationModelCapabilityService;
import com.stonewu.fusion.service.generation.image.ImageGenerationService;
import com.stonewu.fusion.service.generation.image.consumer.ImageGenerationConsumer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * generate_image 异步提交模式（A 方案）的单测。
 * <p>
 * 关注两点：waitForCompletion=false 时必须走 submitTask 立即返回（不能走 submitAndWait 阻塞），
 * 且 assetItemId 要作为 bizOwner 落到任务上，否则消费者无法自动回填子资产。
 */
class GenerateImageToolExecutorAsyncTests {

    private final AiModelService aiModelService = mock(AiModelService.class);
    private final ImageGenerationService imageGenerationService = mock(ImageGenerationService.class);
    private final ImageGenerationConsumer imageGenerationConsumer = mock(ImageGenerationConsumer.class);
    private final GenerationModelCapabilityService capabilityService = mock(GenerationModelCapabilityService.class);

    private GenerateImageToolExecutor newExecutor() {
        when(aiModelService.getDefaultByType(2)).thenReturn(AiModel.builder().id(5L).code("doubao-seedream-5-0").build());
        when(imageGenerationConsumer.submitTask(any(ImageTask.class))).thenReturn("task-abc");
        // validateImageTask 内部依赖真实校验，单测里直接放行
        when(capabilityService.resolveImageCapability(any(AiModel.class))).thenReturn(null);
        return new GenerateImageToolExecutor(aiModelService, imageGenerationService, imageGenerationConsumer, capabilityService);
    }

    @Test
    void asyncModeSubmitsAndReturnsImmediately() throws Exception {
        GenerateImageToolExecutor executor = newExecutor();

        String result = executor.execute(
                "{\"prompt\":\"一位古装少女\",\"assetItemId\":31,\"waitForCompletion\":false}",
                mock(ToolExecutionContext.class));

        JSONObject json = JSONUtil.parseObj(result);
        assertThat(json.getStr("status")).isEqualTo("submitted");
        assertThat(json.getStr("imageTaskId")).isEqualTo("task-abc");
        assertThat(json.getLong("assetItemId")).isEqualTo(31L);

        // 关键：异步模式不得走同步等待
        verify(imageGenerationConsumer, never()).submitAndWait(any(), anyLong());
        verify(imageGenerationConsumer).submitTask(org.mockito.ArgumentMatchers.argThat(task ->
                "asset_item".equals(task.getBizOwnerType()) && Long.valueOf(31L).equals(task.getBizOwnerId())));
    }

    @Test
    void asyncModeWithoutAssetItemIdStillSubmits() {
        GenerateImageToolExecutor executor = newExecutor();

        String result = executor.execute(
                "{\"prompt\":\"一个场景\",\"waitForCompletion\":false}",
                mock(ToolExecutionContext.class));

        JSONObject json = JSONUtil.parseObj(result);
        assertThat(json.getStr("status")).isEqualTo("submitted");
        assertThat(json.get("assetItemId")).isNull();
        verify(imageGenerationConsumer).submitTask(org.mockito.ArgumentMatchers.argThat(task ->
                task.getBizOwnerType() == null && task.getBizOwnerId() == null));
    }

    @Test
    void invalidAssetItemIdIsRejectedBeforeSubmitting() {
        GenerateImageToolExecutor executor = newExecutor();

        String result = executor.execute(
                "{\"prompt\":\"x\",\"assetItemId\":\"abc\",\"waitForCompletion\":false}",
                mock(ToolExecutionContext.class));

        assertThat(JSONUtil.parseObj(result).getStr("status")).isEqualTo("error");
        verify(imageGenerationConsumer, never()).submitTask(any());
    }
}
