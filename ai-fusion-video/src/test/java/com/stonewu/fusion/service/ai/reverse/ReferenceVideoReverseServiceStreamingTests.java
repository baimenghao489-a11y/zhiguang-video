package com.stonewu.fusion.service.ai.reverse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 反推流式进度解析的单测。
 * <p>
 * 这段逻辑必须在 JSON「还不合法」的时候工作：模型一条一条吐镜头对象，
 * 中途文本永远是截断的。因此重点验证三件事——只数闭合的对象、字符串里的
 * 花括号不参与计数、预览只取当前正在写的那一段。
 */
class ReferenceVideoReverseServiceStreamingTests {

    @Test
    @DisplayName("完整 JSON：按 shots 数组里的顶层对象计数")
    void countsCompletedShots() {
        String json = """
                {"projectName":"测试","shots":[
                  {"index":1,"content":"第一个镜头"},
                  {"index":2,"content":"第二个镜头"}
                ]}
                """;
        assertThat(ReferenceVideoReverseService.scanShots(json).completed()).isEqualTo(2);
    }

    @Test
    @DisplayName("截断输出：只数已闭合的对象，正在写的那个不算")
    void ignoresUnclosedShot() {
        String partial = """
                {"shots":[
                  {"index":1,"content":"第一个镜头"},
                  {"index":2,"content":"第二个镜头"},
                  {"index":3,"content":"第三个镜头还在
                """;
        ReferenceVideoReverseService.ShotScan scan = ReferenceVideoReverseService.scanShots(partial);
        assertThat(scan.completed()).isEqualTo(2);
        // 预览要落在第三个镜头里，用户才能看到正在写什么
        assertThat(ReferenceVideoReverseService.previewOf(partial, scan.lastObjectEnd()))
                .contains("第三个镜头还在");
    }

    @Test
    @DisplayName("镜头描述里的花括号与转义引号不影响计数")
    void skipsBracesInsideStrings() {
        String json = """
                {"shots":[
                  {"index":1,"content":"画面里有 {大括号} 和 \\"引号\\"，还有 }"},
                  {"index":2,"content":"正常镜头"}
                ]}
                """;
        assertThat(ReferenceVideoReverseService.scanShots(json).completed()).isEqualTo(2);
    }

    @Test
    @DisplayName("shots 数组已闭合：不把 result 末尾的括号算成镜头")
    void stopsAtArrayEnd() {
        String json = """
                {"shots":[{"index":1,"content":"唯一镜头"}],"videoSummary":"{}"}
                """;
        assertThat(ReferenceVideoReverseService.scanShots(json).completed()).isEqualTo(1);
    }

    @Test
    @DisplayName("还没输出到 shots 时计数为 0，预览为空")
    void handlesTextBeforeShots() {
        String reasoning = "我先看一下视频的整体结构……";
        ReferenceVideoReverseService.ShotScan scan = ReferenceVideoReverseService.scanShots(reasoning);
        assertThat(scan.completed()).isZero();
        assertThat(ReferenceVideoReverseService.previewOf(reasoning, scan.lastObjectEnd()))
                .contains("整体结构");
    }

    @Test
    @DisplayName("超长预览截断到末尾并加省略号，换行压成空格")
    void truncatesPreview() {
        String content = "镜头描述\n".repeat(200);
        String preview = ReferenceVideoReverseService.previewOf(content, 0);
        assertThat(preview).hasSizeLessThanOrEqualTo(261).startsWith("…").doesNotContain("\n");
    }

    @Test
    @DisplayName("推理内容的预览压成单行并加前缀，空内容返回 null")
    void formatsThinkingPreview() {
        String thinking = "先判断品类\n再估算镜头时长\n然后写第一镜";
        String preview = ReferenceVideoReverseService.tailOf(thinking, "思考中：");
        assertThat(preview).startsWith("思考中：").doesNotContain("\n").contains("先判断品类");
        assertThat(ReferenceVideoReverseService.tailOf("   ", "思考中：")).isNull();
    }

    @Test
    @DisplayName("思考预览可按自定义长度截断，长思考留尾部并加省略号")
    void truncatesThinkingPreviewToCustomBudget() {
        String thinking = "甲".repeat(3000);
        String preview = ReferenceVideoReverseService.tailOf(thinking, "思考中：", 1200);
        // 前缀 + 省略号 + 1200 字
        assertThat(preview).startsWith("思考中：…").hasSize(4 + 1 + 1200);
    }
}
