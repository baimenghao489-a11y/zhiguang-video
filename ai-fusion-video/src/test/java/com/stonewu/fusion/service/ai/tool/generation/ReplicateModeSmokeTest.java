package com.stonewu.fusion.service.ai.tool.generation;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.entity.ai.AiModel;
import com.stonewu.fusion.service.ai.AiModelService;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.generation.GenerationModelCapabilityService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 复刻模式冒烟测试（会真实提交一次视频生成任务，默认不执行）
 * <p>
 * 运行：mvn test -Dtest=ReplicateModeSmokeTest -Dreplicate.smoke=true
 * 前置：项目 8 的分镜 116 已有素材缓存；默认视频模型为 doubao-seedance-2-0-fast。
 */
@SpringBootTest
@EnabledIfSystemProperty(named = "replicate.smoke", matches = "true")
class ReplicateModeSmokeTest {

    private static final long ITEM_ID = 116L;
    private static final long USER_ID = 1L;

    @Autowired
    private GenerateVideoToolExecutor executor;
    @Autowired
    private AiModelService aiModelService;
    @Autowired
    private GenerationModelCapabilityService capabilityService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("默认视频模型声明支持参考视频/音频（复刻前提）")
    void modelSupportsReplicate() {
        AiModel model = aiModelService.getDefaultByType(3);
        assertNotNull(model, "未配置默认视频模型");
        GenerationModelCapabilityService.VideoModelCapability cap =
                capabilityService.resolveVideoCapability(model);
        System.out.println("[replicate-smoke] model=" + model.getCode()
                + " refVideo=" + cap.supportsReferenceVideos()
                + " refAudio=" + cap.supportsReferenceAudios()
                + " maxVideos=" + cap.maxReferenceVideos()
                + " exclusive=" + cap.exclusiveInputModes());
        assertTrue(cap.supportsReferenceVideos(), "模型必须支持参考视频，否则复刻不成立");
    }

    @Test
    @DisplayName("提交一镜：任务确实带上参考视频/音频，并开启音频生成")
    void submitWithReplicate() {
        String input = JSONUtil.createObj()
                .set("prompt", "女主对着镜头举起手机，语速轻快地开口说{谁懂啊？}，镜头缓慢推近。")
                .set("storyboardItemId", ITEM_ID)
                .set("firstFrameImageUrl", "https://example.com/should-be-ignored.jpg")
                .set("ratio", "9:16")
                .set("duration", 5)
                .set("waitForCompletion", false)
                .toString();

        String result = executor.execute(input, ToolExecutionContext.builder()
                .userId(USER_ID).ownerType(1).ownerId(USER_ID).build());
        System.out.println("[replicate-smoke] result=" + result);

        JSONObject json = JSONUtil.parseObj(result);
        assertEquals("submitted", json.getStr("status"), "应异步提交成功: " + result);
        assertTrue(json.getBool("replicateMode", false), "本镜应走复刻模式: " + result);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT reference_video_urls, reference_audio_urls, reference_image_urls, first_frame_image_url,"
                        + " generate_audio, prompt FROM afv_video_task WHERE biz_owner_id=? ORDER BY id DESC LIMIT 1",
                ITEM_ID);
        System.out.println("[replicate-smoke] task=" + row);

        String refVideo = String.valueOf(row.get("reference_video_urls"));
        assertTrue(refVideo != null && refVideo.contains("shot-materials"),
                "任务应带原片切片作为参考视频: " + refVideo);
        String refAudio = String.valueOf(row.get("reference_audio_urls"));
        assertTrue(refAudio != null && refAudio.contains("shot-materials"),
                "任务应带原片音频作为参考音频: " + refAudio);
        assertTrue(row.get("first_frame_image_url") == null,
                "复刻模式必须清空首帧（与参考视频互斥）");
        // MySQL tinyint 取出来是 Integer 1，不是 Boolean
        Object audioFlag = row.get("generate_audio");
        assertTrue(audioFlag instanceof Number && ((Number) audioFlag).intValue() == 1,
                "应开启音频生成，实际=" + audioFlag);

        String taskPrompt = String.valueOf(row.get("prompt"));
        assertTrue(taskPrompt.contains("视频1"), "提示词应说明视频1的语义");
        assertTrue(taskPrompt.contains("谁懂啊"), "台词必须写进提示词");
    }
}
