package com.stonewu.fusion.service.storyboard;

import com.stonewu.fusion.entity.storyboard.StoryboardItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 镜头素材包冒烟测试（需真实 MySQL + OSS + ffmpeg，默认不执行）
 * <p>
 * 运行方式：mvn test -Dtest=ShotMaterialSmokeTest -Dshot.material.smoke=true
 * 依赖项目 8 的既有分镜数据（原片地址在 afv_project.properties.sourceVideoUrl）。
 */
@SpringBootTest
@EnabledIfSystemProperty(named = "shot.material.smoke", matches = "true")
class ShotMaterialSmokeTest {

    @Autowired
    private StoryboardShotMaterialService service;
    @Autowired
    private StoryboardService storyboardService;

    @Test
    @DisplayName("5 秒镜头：视频/音频/首帧三件套齐全")
    void normalShot() {
        StoryboardShotMaterialService.ShotMaterial m = ensure(116L);
        System.out.println("[smoke] item116 = " + m);
        assertNotNull(m.videoUrl(), "5 秒镜头应有视频片段");
        assertNotNull(m.audioUrl(), "应有音频片段");
        assertNotNull(m.firstFrameUrl(), "应有首帧截图");
        assertTrue(m.videoUrl().startsWith("http"), "素材必须是公网地址");
    }

    @Test
    @DisplayName("12.5 秒镜头：不超过 15 秒上限，不截断")
    void nearLimitShot() {
        StoryboardShotMaterialService.ShotMaterial m = ensure(117L);
        System.out.println("[smoke] item117 = " + m);
        assertNotNull(m.videoUrl());
        assertNotNull(m.audioUrl());
    }

    @Test
    @DisplayName("3.4 秒镜头：短于参考视频下限，只出音频与首帧")
    void tooShortShot() {
        StoryboardShotMaterialService.ShotMaterial m = ensure(138L);
        System.out.println("[smoke] item138 = " + m);
        assertNull(m.videoUrl(), "3.4 秒短于 4 秒下限，不应出视频片段");
        assertNotNull(m.audioUrl(), "音频不受时长下限限制");
        assertNotNull(m.firstFrameUrl());
    }

    private StoryboardShotMaterialService.ShotMaterial ensure(Long itemId) {
        StoryboardItem item = storyboardService.getItemById(itemId);
        assertNotNull(item, "分镜条目不存在: " + itemId);
        // force=true：忽略缓存，真实走一遍裁切
        return service.ensureMaterials(item, true);
    }
}
