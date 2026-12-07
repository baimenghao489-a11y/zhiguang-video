package com.stonewu.fusion.service.ai.reverse;

import com.stonewu.fusion.entity.storyboard.Storyboard;
import com.stonewu.fusion.entity.storyboard.StoryboardItem;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ReverseShot;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.CheckReport;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.Issue;
import com.stonewu.fusion.service.storyboard.StoryboardService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 分镜完整性检查器的规则回归。
 * <p>
 * 重点是台词一致性：此前「分镜有台词、但提示词没写台词」只能靠人工听成品才发现，
 * 这里把它固化成可执行断言，避免同类问题再次漏到生成环节。
 * <p>
 * 纯规则计算，不依赖数据库与模型，因此在任何环境都能运行。
 */
class StoryboardCompletenessCheckerTests {

    private final StoryboardCompletenessChecker checker = new StoryboardCompletenessChecker(null);

    @Test
    @DisplayName("台词未写入视频提示词时必须报 error")
    void dialogueMissingFromPrompt() {
        ReverseShot shot = shot(
                "近景", "平视", "缓慢推镜", "硬切",
                "中年女性站在厨房台面前抬头看镜头",
                "厂长：这价谁让你压的",
                "人物抬头看向镜头，嘴唇开合说台词",
                4.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertTrue(report.errorCount() > 0, "应报错");
        assertFalse(report.readyForGeneration(), "有阻塞问题不应允许生成");
        assertTrue(hasMessage(report, "台词未写入视频提示词"),
                "应明确指出台词没进提示词，实际：" + dump(report));
    }

    @Test
    @DisplayName("台词已写入视频提示词时不报该错误")
    void dialoguePresentInPrompt() {
        ReverseShot shot = shot(
                "近景", "平视", "缓慢推镜", "硬切",
                "中年女性站在厨房台面前抬头看镜头",
                "厂长：这价谁让你压的",
                "人物抬头看向镜头，说「对白：厂长：这价谁让你压的」，表情紧绷",
                4.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertFalse(hasMessage(report, "台词未写入视频提示词"),
                "台词已在提示词中，不应报错，实际：" + dump(report));
    }

    @Test
    @DisplayName("提示词要求说话但台词为空时同样报 error")
    void promptSpeaksWithoutDialogue() {
        ReverseShot shot = shot(
                "中景", "平视", "固定", "硬切",
                "年轻男性站在仓库门口",
                null,
                "人物头微微前探，嘴唇开合说台词，双手扶着门框",
                4.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertTrue(hasMessage(report, "但分镜台词为空"),
                "应指出提示词要说话却没台词，实际：" + dump(report));
    }

    @Test
    @DisplayName("台词过长而时长过短时给 warn")
    void dialogueTooLongForDuration() {
        ReverseShot shot = shot(
                "近景", "平视", "固定", "硬切",
                "女性面对镜头口播",
                "女主：大家好今天想跟你们聊一个特别容易被忽略的细节",
                "女性面对镜头说「对白：女主：大家好今天想跟你们聊一个特别容易被忽略的细节」",
                2.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertTrue(report.warnCount() > 0, "应给出时长警告，实际：" + dump(report));
        assertTrue(hasMessage(report, "会被压得过快"), "应说明语速过快");
    }

    @Test
    @DisplayName("字段齐全的镜头不产生 error 与 warn")
    void completePasses() {
        ReverseShot shot = shot(
                "近景", "平视", "缓慢推镜", "硬切",
                "五十多岁女性在仓库中抱起白色粉罐",
                "老妈：这一罐够全家喝一个月",
                "五十多岁女性双手抱起白色罐体，正面朝向镜头说「对白：老妈：这一罐够全家喝一个月」，"
                        + "浅景深，暖调，35mm 镜头，缓慢推近",
                5.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertEquals(0, report.errorCount(), "不应有 error，实际：" + dump(report));
        assertEquals(0, report.warnCount(), "不应有 warn，实际：" + dump(report));
        assertTrue(report.readyForGeneration(), "应允许生成");
        assertEquals(1, report.passShots(), "应有一个镜头通过");
    }

    // ========== sd2-pe 规范自检 ==========

    @Test
    @DisplayName("一镜内出现多种运镜时给 warn")
    void multipleCameraMovesWarned() {
        ReverseShot shot = shot(
                "中景", "平视", "缓慢推镜", "硬切",
                "女性站在客厅里",
                null,
                "人物先缓慢推近，随后横移跟拍，最后固定",
                5.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertTrue(hasMessage(report, "种运镜"), "应报一镜多运镜，实际：" + dump(report));
    }

    @Test
    @DisplayName("同一运镜的不同写法不应被数成多种")
    void cameraMoveSynonymsCountedOnce() {
        ReverseShot shot = shot(
                "中景", "平视", "缓慢推镜", "硬切",
                "女性站在客厅里",
                null,
                "镜头缓慢推近，中段继续推镜头，最后停在面部特写",
                5.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertFalse(hasMessage(report, "种运镜"),
                "「推近」与「推镜头」是同一种运镜，不应报多运镜，实际：" + dump(report));
    }

    @Test
    @DisplayName("运镜字段与提示词正文矛盾时给 warn")
    void cameraMoveFieldMismatchWarned() {
        ReverseShot shot = shot(
                "中景", "平视", "固定", "硬切",
                "女性站在客厅里",
                null,
                "镜头缓慢推近到面部",
                5.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertTrue(hasMessage(report, "运镜字段写"),
                "应报字段与正文不一致，实际：" + dump(report));
    }

    @Test
    @DisplayName("含易崩坏动作时给 warn")
    void crashProneActionWarned() {
        ReverseShot shot = shot(
                "全景", "平视", "固定", "硬切",
                "两人在院子里追逐",
                null,
                "两个孩子在院子里奔跑追逐，中途跳跃",
                5.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertTrue(hasMessage(report, "含易崩坏动作"), "应报易崩动作，实际：" + dump(report));
    }

    @Test
    @DisplayName("同镜冷暖两套光影并存时给 warn")
    void colorTempConflictWarned() {
        ReverseShot shot = shot(
                "中景", "平视", "固定", "硬切",
                "女性站在窗边",
                null,
                "米白色针织衫女性站在窗边，暖调夕阳光打亮侧脸，背景冷蓝月光",
                5.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertTrue(hasMessage(report, "两套光影"), "应报光影冲突，实际：" + dump(report));
    }

    @Test
    @DisplayName("从参考图里取具体元素却没写图号时给 info 提示")
    void referenceImageWithoutIndexHinted() {
        ReverseShot shot = shot(
                "中景", "平视", "固定", "硬切",
                "女性站在客厅里",
                null,
                "参考图里的人物保持一致，米白色针织衫站在窗边",
                5.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertTrue(hasMessage(report, "没写图号"), "应提示补图号，实际：" + dump(report));
    }

    @Test
    @DisplayName("「与参考图一致」这类整体还原约束不要求图号")
    void referenceImageConsistencyNotFlagged() {
        // 真实分镜里 10 个镜头里 8 个都是这个写法，误报会直接淹掉真问题
        ReverseShot shot = shot(
                "近景", "平视", "固定", "硬切",
                "深蓝色U盘立在黑色台面上",
                null,
                "深蓝色透明外壳U盘直立，白色丝印「64GB」，产品外形与参考图一致，颜色无偏色",
                5.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertFalse(hasMessage(report, "没写图号"),
                "整体还原约束不需要图号，不应提示，实际：" + dump(report));
    }

    @Test
    @DisplayName("参考图已带编号时不提示")
    void referenceImageWithIndexPasses() {
        ReverseShot shot = shot(
                "中景", "平视", "固定", "硬切",
                "女性站在客厅里",
                null,
                "参考图里的人物与图片1 保持一致，米白色针织衫站在窗边",
                5.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertFalse(hasMessage(report, "没写图号"),
                "已写「图片1」，不应提示补图号，实际：" + dump(report));
    }

    @Test
    @DisplayName("模糊词按长词优先，不重复报短词")
    void vagueWordLongestFirst() {
        ReverseShot shot = shot(
                "中景", "平视", "固定", "硬切",
                "女性站在客厅里",
                null,
                "米白色针织衫女性站在客厅，整体高级感很强",
                5.0);

        CheckReport report = checker.checkShots(List.of(shot));

        List<String> vagueMessages = new ArrayList<>();
        for (Issue issue : allIssues(report)) {
            if (issue.message() != null && issue.message().startsWith("含空泛形容")) {
                vagueMessages.add(issue.message());
            }
        }
        assertEquals(1, vagueMessages.size(), "空泛形容只应报一次，实际：" + vagueMessages);
        assertEquals("含空泛形容：高级感", vagueMessages.get(0),
                "应命中长词「高级感」而不是「高级」");
    }

    @Test
    @DisplayName("提示词超过 200 字时按 sd2-pe 硬约束给 warn")
    void promptTooLongWarned() {
        String longPrompt = "米白色针织衫女性在客厅缓慢推镜说话，暖调柔光".repeat(12);

        ReverseShot shot = shot(
                "中景", "平视", "缓慢推镜", "硬切",
                "女性站在客厅里",
                null,
                longPrompt,
                5.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertTrue(longPrompt.length() > 200, "用例本身要超 200 字，实际 " + longPrompt.length());
        assertTrue(hasMessage(report, "超过建议上限 200 字"),
                "应报提示词过长，实际：" + dump(report));
    }

    @Test
    @DisplayName("已有素材时，只有「以图为首帧」这类约束才提示互斥，素材说明里的「首帧」不提示")
    void replicateFirstFrameConflictHinted() {
        StoryboardService service = mock(StoryboardService.class);
        when(service.getById(1L)).thenReturn(mock(Storyboard.class));
        when(service.listItems(1L)).thenReturn(List.of(
                item("1", "图片1：原片本镜头首帧（构图、主体与光影参考），视频1：原片本镜头片段"),
                item("2", "以图片1为首帧，人物从低头转为抬头看镜头，米白色针织衫")));

        CheckReport report = new StoryboardCompletenessChecker(service).checkStoryboard(1L);

        assertTrue(messagesOf(report, "1", "首帧约束").isEmpty(),
                "素材说明里的「首帧」不是约束，不应提示，实际：" + dump(report));
        assertTrue(messagesOf(report, "2", "首帧约束").size() == 1,
                "「以图片1为首帧」应提示与复刻互斥，实际：" + dump(report));
    }

    @Test
    @DisplayName("缺必填项时逐项报出，不只报第一条")
    void reportsAllBlockingFields() {
        ReverseShot shot = shot(
                null, null, null, null,
                "",
                null,
                null,
                0.0);

        CheckReport report = checker.checkShots(List.of(shot));

        assertTrue(hasMessage(report, "缺少画面描述"), "应报缺画面描述");
        assertTrue(hasMessage(report, "缺少视频提示词"), "应报缺提示词");
        assertTrue(hasMessage(report, "缺少有效时长"), "应报缺时长");
    }

    @Test
    @DisplayName("空镜头列表按阻塞处理")
    void emptyShotsBlocked() {
        CheckReport report = checker.checkShots(List.of());

        assertEquals(0, report.totalShots());
        assertFalse(report.readyForGeneration(), "空分镜不应判定为可生成");
        assertTrue(report.errorCount() > 0, "应报无镜头");
    }

    private ReverseShot shot(String shotType, String cameraAngle, String cameraMovement,
                             String transition, String content, String dialogue,
                             String videoPrompt, double durationSec) {
        BigDecimal end = BigDecimal.valueOf(durationSec);
        return new ReverseShot(
                1,
                BigDecimal.ZERO,
                end,
                shotType,
                cameraAngle,
                cameraMovement,
                transition,
                content,
                "主体",
                "动作",
                "场景与光",
                "暖调",
                dialogue,
                null,
                "黄金 3 秒钩子",
                videoPrompt,
                "人脸五官对称自然，人体结构比例正常，产品无穿模无变形",
                // 有台词时声音描述是必填项，这里统一给值，避免干扰其他规则的断言
                "同期人声，女声清亮，语速偏快；背景安静，偶有纸箱摩擦声",
                // 焦距与器材属于 info 级，给值同样是为了不干扰其他断言
                "50mm",
                "三脚架");
    }

    /**
     * 构造一条带参考素材的分镜条目——素材存在才可能走复刻，这是首帧互斥规则的前提。
     */
    private StoryboardItem item(String shotNumber, String videoPrompt) {
        return StoryboardItem.builder()
                .shotNumber(shotNumber)
                .sortOrder(Integer.parseInt(shotNumber) - 1)
                .content("画面内容")
                .videoPrompt(videoPrompt)
                .duration(BigDecimal.valueOf(5))
                .customData("{\"materialVideoUrl\":\"https://oss.example.com/shot.mp4\"}")
                .build();
    }

    private List<String> messagesOf(CheckReport report, String shotNumber, String keyword) {
        List<String> messages = new ArrayList<>();
        for (var shot : report.shots()) {
            if (!shotNumber.equals(shot.shotNumber())) {
                continue;
            }
            for (Issue issue : shot.issues()) {
                if (issue.message() != null && issue.message().contains(keyword)) {
                    messages.add(issue.message());
                }
            }
        }
        return messages;
    }

    private List<Issue> allIssues(CheckReport report) {
        List<Issue> all = new ArrayList<>();
        for (var shot : report.shots()) {
            all.addAll(shot.issues());
        }
        all.addAll(report.globalIssues());
        return all;
    }

    private boolean hasMessage(CheckReport report, String keyword) {
        for (var shot : report.shots()) {
            for (Issue issue : shot.issues()) {
                if (issue.message() != null && issue.message().contains(keyword)) {
                    return true;
                }
            }
        }
        for (Issue issue : report.globalIssues()) {
            if (issue.message() != null && issue.message().contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private String dump(CheckReport report) {
        StringBuilder sb = new StringBuilder();
        for (var shot : report.shots()) {
            for (Issue issue : shot.issues()) {
                sb.append('[').append(issue.severity()).append(']')
                        .append(issue.field()).append(": ")
                        .append(issue.message()).append(" | ");
            }
        }
        for (Issue issue : report.globalIssues()) {
            sb.append("[global-").append(issue.severity()).append("] ")
                    .append(issue.message()).append(" | ");
        }
        return sb.toString();
    }
}
