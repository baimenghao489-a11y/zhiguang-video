package com.stonewu.fusion.service.ai.tool.asset;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.entity.generation.ImageTask;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.ai.tool.generation.GenerateImageToolExecutor;
import com.stonewu.fusion.service.generation.image.ImageGenerationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 图片异步生图 + 自动回填冒烟测试（需真实 MySQL + Redis + 生图模型，默认不执行）
 * <p>
 * 运行方式：mvn test -Dtest=ImageAsyncAttachSmokeTest -Dimage.async.smoke=true
 * <p>
 * ⚠️ 运行前请先停掉本机后端：测试 JVM 也会启动生图消费者，两个消费者同时消费同一 Redis 队列
 * 会打乱并发计数，得到的并发结论不可信。
 * <p>
 * 验证 A 方案（图片异步化）的三个关键点：
 * 1. generate_image(waitForCompletion=false) 立即返回 submitted，不阻塞；
 * 2. 任务落库时带 biz_owner_type/biz_owner_id；
 * 3. 消费者完成后自动把图片写回子资产，wait_asset_images 能等到它。
 * <p>
 * 测试结束后会把子资产的 image_url/source_type/ai_prompt 还原，不留脏数据。
 */
@SpringBootTest
@EnabledIfSystemProperty(named = "image.async.smoke", matches = "true")
class ImageAsyncAttachSmokeTest {

    /** 被测子资产（选一个已存在且原本有图的，便于对比与还原） */
    private static final long ITEM_ID = 25L;

    @Autowired
    private GenerateImageToolExecutor generateImageTool;

    @Autowired
    private WaitAssetImagesToolExecutor waitAssetImagesTool;

    @Autowired
    private ImageGenerationService imageGenerationService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("异步提交 → 队列执行 → 自动回填子资产")
    void asyncSubmitThenAutoAttach() {
        Map<String, Object> before = jdbcTemplate.queryForMap(
                "SELECT image_url, source_type, ai_prompt FROM afv_asset_item WHERE id = ?", ITEM_ID);
        ToolExecutionContext ctx = ToolExecutionContext.builder().userId(1L).build();

        try {
            String submit = generateImageTool.execute(JSONUtil.createObj()
                    .set("prompt", "一个道具设定图，一只陶土茶杯，纯白背景，简洁线条")
                    .set("assetItemId", ITEM_ID)
                    .set("waitForCompletion", false)
                    .toString(), ctx);
            System.out.println("[smoke] submit = " + submit);

            JSONObject submitted = JSONUtil.parseObj(submit);
            assertEquals("submitted", submitted.getStr("status"), "异步模式必须立即返回 submitted");
            String taskId = submitted.getStr("imageTaskId");
            assertNotNull(taskId, "应返回 imageTaskId");

            ImageTask task = imageGenerationService.getByTaskId(taskId);
            assertEquals("asset_item", task.getBizOwnerType(), "任务必须带业务归属类型");
            assertEquals(ITEM_ID, task.getBizOwnerId(), "任务必须带业务归属ID");

            String waited = waitAssetImagesTool.execute(JSONUtil.createObj()
                    .set("itemIds", new long[]{ITEM_ID})
                    .set("timeoutSeconds", 240)
                    .toString(), ctx);
            System.out.println("[smoke] wait = " + waited);
            assertEquals("success", JSONUtil.parseObj(waited).getStr("status"), "等待结果应为 success：" + waited);

            Map<String, Object> after = jdbcTemplate.queryForMap(
                    "SELECT image_url, source_type, ai_prompt FROM afv_asset_item WHERE id = ?", ITEM_ID);
            assertNotNull(after.get("image_url"), "子资产应被回填 image_url");
            assertNotEquals(before.get("image_url"), after.get("image_url"), "图片应被新生成的替换");
            assertEquals(2, ((Number) after.get("source_type")).intValue(), "来源应标记为 AI 生成");
            System.out.println("[smoke] after = " + after);
        } finally {
            jdbcTemplate.update(
                    "UPDATE afv_asset_item SET image_url = ?, source_type = ?, ai_prompt = ? WHERE id = ?",
                    before.get("image_url"), before.get("source_type"), before.get("ai_prompt"), ITEM_ID);
            System.out.println("[smoke] 已还原子资产 " + ITEM_ID);
        }
    }
}
