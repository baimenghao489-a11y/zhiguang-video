package com.stonewu.fusion.service.ai.reverse;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.CheckReport;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.Issue;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.ShotCheck;
import com.stonewu.fusion.service.ai.reverse.StoryboardTaskDtos.TaskState;
import com.stonewu.fusion.service.ai.reverse.StoryboardTaskService.StoredTask;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 任务状态在 Redis 中的序列化往返测试。
 * <p>
 * 任务状态以 JSON 落 Redis，若 record 无法正确往返，表现是「任务一直查不到」
 * 或「完成后报告变空」，这类问题在 HTTP 层很难看出来，因此在单元层锁住。
 */
class StoryboardTaskStateSerializationTests {

    private static final ObjectMapper JSON = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    @Test
    void 运行中状态往返后保留阶段与进度() throws Exception {
        TaskState running = state(StoryboardTaskDtos.STATUS_RUNNING, null, 40)
                .running("规则检查", 40);

        StoredTask back = roundTrip(new StoredTask(7L, running));

        assertEquals(7L, back.userId());
        assertEquals(StoryboardTaskDtos.STATUS_RUNNING, back.state().status());
        assertEquals("规则检查", back.state().stage());
        assertEquals(40, back.state().progress());
        assertFalse(back.state().finished());
    }

    @Test
    void 成功状态往返后保留报告明细() throws Exception {
        CheckReport report = new CheckReport(
                12L, 2, 1, 1, 1, 0, false,
                List.of(new ShotCheck(101L, "1", "工厂办公室午后", List.of(
                        new Issue("videoPrompt", "视频提示词", StoryboardCheckDtos.SEVERITY_ERROR,
                                "台词未写入视频提示词：「这罐粉够吃一个月」",
                                "在提示词中写明对白"))),
                        new ShotCheck(102L, "2", "罐体特写", List.of())),
                List.of(new Issue("duration", "总时长", StoryboardCheckDtos.SEVERITY_WARN,
                        "总时长 3 秒，过短", "建议 15 秒以上")));

        TaskState succeeded = state(StoryboardTaskDtos.STATUS_RUNNING, null, 90).succeeded(report, null);

        StoredTask back = roundTrip(new StoredTask(7L, succeeded));

        assertEquals(StoryboardTaskDtos.STATUS_SUCCEEDED, back.state().status());
        assertTrue(back.state().finished());
        assertEquals(100, back.state().progress());
        CheckReport restored = back.state().report();
        assertEquals(2, restored.totalShots());
        assertEquals(1, restored.errorCount());
        assertEquals(1, restored.shots().size() - 1);
        assertEquals("videoPrompt", restored.shots().get(0).issues().get(0).field());
        assertEquals(StoryboardCheckDtos.SEVERITY_ERROR,
                restored.shots().get(0).issues().get(0).severity());
        assertEquals("总时长", restored.globalIssues().get(0).label());
    }

    @Test
    void 失败状态往返后保留失败原因() throws Exception {
        TaskState failed = state(StoryboardTaskDtos.STATUS_RUNNING, null, 15)
                .failed("补全结果解析失败: Unrecognized field");

        StoredTask back = roundTrip(new StoredTask(7L, failed));

        assertEquals(StoryboardTaskDtos.STATUS_FAILED, back.state().status());
        assertTrue(back.state().finished());
        assertEquals("补全结果解析失败: Unrecognized field", back.state().error());
    }

    /**
     * 内部方法 {@code finished()} 不应被序列化成字段。
     * 多出来的键虽能被宽容解析，但会污染状态体积，且容易被前端误当成真实字段。
     */
    @Test
    void 状态序列化不包含内部判定方法() throws Exception {
        String json = JSON.writeValueAsString(state(StoryboardTaskDtos.STATUS_PENDING, null, 0));
        assertFalse(json.contains("\"finished\""), "finished() 不应出现在 JSON 中: " + json);
    }

    /**
     * 反推任务的关键字段：运行中的阶段/片段/已识别镜头数，以及成功后的完整镜头卡。
     * 反推是耗时最长的一类任务，状态丢一次用户就要重跑几分钟，必须锁住。
     */
    @Test
    void 反推任务往返后保留流式片段与镜头卡() throws Exception {
        TaskState running = state(StoryboardTaskDtos.STATUS_RUNNING, null, 0)
                .streaming("已识别 2 个镜头，继续生成中", 45,
                        "{\"index\":3,\"content\":\"第三个镜头正在写", 2);

        StoredTask paused = roundTrip(new StoredTask(7L, running));
        assertEquals("已识别 2 个镜头，继续生成中", paused.state().stage());
        assertEquals(45, paused.state().progress());
        assertEquals(2, paused.state().draftShotCount());
        assertTrue(paused.state().preview().contains("第三个镜头正在写"));

        ReverseVideoDtos.ReverseShot shot = new ReverseVideoDtos.ReverseShot(
                1, new BigDecimal("0"), new BigDecimal("2.5"),
                "特写", "平视", "固定", "硬切", "罐体占满画面",
                null, null, null, null, null, null, null,
                "products/xxx.jpg, 罐体特写, 冷调", null, "无人声，环境音为风声",
                "35mm", "三脚架");
        ReverseVideoDtos.ReverseResult result = new ReverseVideoDtos.ReverseResult(
                "反推项目", "美妆", new BigDecimal("12.5"), "一条产品向短视频", List.of(shot));

        ReverseVideoDtos.ApplyResult applied = new ReverseVideoDtos.ApplyResult(
                301L, 401L, 501L, 601L, 1, null);

        StoredTask done = roundTrip(new StoredTask(7L, running.succeededWithReverse(result, applied)));
        assertEquals(StoryboardTaskDtos.STATUS_SUCCEEDED, done.state().status());
        assertEquals(1, done.state().reverse().shots().size());
        assertEquals("罐体占满画面", done.state().reverse().shots().get(0).content());
        assertEquals("35mm", done.state().reverse().shots().get(0).focalLength());
        // 反推成功后自动落库，项目 id 要跟着任务状态回来，前端据此跳转
        assertEquals(301L, done.state().apply().projectId());
        assertEquals(601L, done.state().apply().storyboardSceneId());
        // 成功后镜头数要跟着结果走，任务中心据此给出「识别出 N 个镜头」
        assertEquals(1, done.state().draftShotCount());
    }

    private StoredTask roundTrip(StoredTask stored) throws Exception {
        return JSON.readValue(JSON.writeValueAsString(stored), StoredTask.class);
    }

    private TaskState state(String status, CheckReport report, int progress) {
        long now = System.currentTimeMillis();
        return new TaskState("task-1", StoryboardTaskDtos.KIND_CHECK, 12L,
                status, "排队中", progress, null, null, report, null, null, null, null, now, now);
    }
}
