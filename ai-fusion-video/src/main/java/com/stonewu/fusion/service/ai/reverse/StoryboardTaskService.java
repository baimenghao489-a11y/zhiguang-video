package com.stonewu.fusion.service.ai.reverse;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ReverseRequest;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ReverseShot;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.AutofixRequest;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.AutofixResult;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.CheckReport;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.CheckRequest;
import com.stonewu.fusion.service.ai.reverse.StoryboardTaskDtos.TaskState;
import com.stonewu.fusion.service.ai.reverse.StoryboardTaskDtos.TaskSubmitResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * 分镜检查任务的提交与状态查询。
 * <p>
 * 为什么要有这一层：补全会调用模型，单次可能数分钟，同步 HTTP 请求会让前端
 * 长时间挂起、网关与浏览器都可能先超时，用户只看到「失败」而拿不到原因。
 * 改为任务后，提交是毫秒级返回，执行在独立线程池，失败原因写入任务状态，
 * 前端能明确区分「还在跑」「跑完了」「为什么失败」。
 * <p>
 * 状态存 Redis 而不是进程内 Map：服务重启后任务状态仍可查询（30 分钟内），
 * 多实例部署时轮询请求落到任意节点也能读到同一份状态。
 */
@Service
@Slf4j
public class StoryboardTaskService {

    /** 任务状态保留时长。超过后轮询会得到 404，前端应提示重新发起。 */
    private static final Duration TASK_TTL = Duration.ofMinutes(30);

    private static final String KEY_PREFIX = "reverse:task:";

    private static final ObjectMapper JSON = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private final StringRedisTemplate redis;
    private final StoryboardCompletenessChecker checker;
    private final StoryboardAutofixService autofixService;
    private final ReferenceVideoReverseService reverseService;
    private final Executor executor;

    public StoryboardTaskService(StringRedisTemplate redis,
                                 StoryboardCompletenessChecker checker,
                                 StoryboardAutofixService autofixService,
                                 ReferenceVideoReverseService reverseService,
                                 @Qualifier("storyboardTaskExecutor") Executor executor) {
        this.redis = redis;
        this.checker = checker;
        this.autofixService = autofixService;
        this.reverseService = reverseService;
        this.executor = executor;
    }

    /**
     * 提交完整性检查任务。
     *
     * @param request 检查请求，storyboardId 与 shots 二选一
     * @param userId  发起人，任务只对本人可见
     * @return 任务 ID
     */
    public TaskSubmitResult submitCheck(CheckRequest request, Long userId) {
        if (request == null) {
            throw new BusinessException(400, "检查请求不能为空");
        }
        Long storyboardId = request.storyboardId();
        List<ReverseShot> shots = request.shots();
        if (storyboardId == null && (shots == null || shots.isEmpty())) {
            throw new BusinessException(400, "storyboardId 与 shots 至少提供一个");
        }
        TaskState state = create(StoryboardTaskDtos.KIND_CHECK, storyboardId, userId);
        executor.execute(() -> runCheck(state.taskId(), storyboardId, shots));
        return new TaskSubmitResult(state.taskId());
    }

    /**
     * 提交自动补全任务。
     *
     * @param request 补全请求，storyboardId 与 shots 二选一
     * @param userId  发起人，任务只对本人可见
     * @return 任务 ID
     */
    public TaskSubmitResult submitAutofix(AutofixRequest request, Long userId) {
        if (request == null) {
            throw new BusinessException(400, "补全请求不能为空");
        }
        Long storyboardId = request.storyboardId();
        List<ReverseShot> shots = request.shots();
        if (storyboardId == null && (shots == null || shots.isEmpty())) {
            throw new BusinessException(400, "storyboardId 与 shots 至少提供一个");
        }
        TaskState state = create(StoryboardTaskDtos.KIND_AUTOFIX, storyboardId, userId);
        executor.execute(() -> runAutofix(state.taskId(), storyboardId, shots, request.modelId()));
        return new TaskSubmitResult(state.taskId());
    }

    /**
     * 提交参考视频反推任务。
     *
     * @param request 反推请求，视频地址必须是外部服务可访问的地址
     * @param userId  发起人，任务只对本人可见
     * @return 任务 ID
     */
    public TaskSubmitResult submitReverse(ReverseRequest request, Long userId) {
        if (request == null) {
            throw new BusinessException(400, "反推请求不能为空");
        }
        TaskState state = create(StoryboardTaskDtos.KIND_REVERSE, null, userId);
        executor.execute(() -> runReverse(state.taskId(), request, userId));
        return new TaskSubmitResult(state.taskId());
    }

    /**
     * 查询任务状态。
     *
     * @param taskId 任务 ID
     * @param userId 当前用户，与创建者不一致时按不存在处理
     * @return 任务状态
     */
    public TaskState getTask(String taskId, Long userId) {
        if (StrUtil.isBlank(taskId)) {
            throw new BusinessException(400, "任务 ID 不能为空");
        }
        String raw = redis.opsForValue().get(KEY_PREFIX + taskId);
        if (StrUtil.isBlank(raw)) {
            throw new BusinessException(404, "任务不存在或已过期（保留 30 分钟），请重新发起");
        }
        StoredTask stored;
        try {
            stored = JSON.readValue(raw, StoredTask.class);
        } catch (Exception e) {
            log.warn("[StoryboardTask] 任务状态解析失败: taskId={}", taskId, e);
            throw new BusinessException(500, "任务状态损坏，请重新发起");
        }
        if (stored.userId() != null && !stored.userId().equals(userId)) {
            throw new BusinessException(404, "任务不存在或已过期（保留 30 分钟），请重新发起");
        }
        return stored.state();
    }

    private TaskState create(String kind, Long storyboardId, Long userId) {
        long now = System.currentTimeMillis();
        String taskId = UUID.randomUUID().toString().replace("-", "");
        TaskState state = new TaskState(taskId, kind, storyboardId,
                StoryboardTaskDtos.STATUS_PENDING, "排队中", 0, null, null, null, null, null, null, null, now, now);
        save(new StoredTask(userId, state));
        log.info("[StoryboardTask] 已提交: taskId={}, kind={}, storyboardId={}, userId={}",
                taskId, kind, storyboardId, userId);
        return state;
    }

    private void runCheck(String taskId, Long storyboardId, List<ReverseShot> shots) {
        try {
            update(taskId, state -> state.running("规则检查", 40));
            CheckReport report = storyboardId != null
                    ? checker.checkStoryboard(storyboardId)
                    : checker.checkShots(shots);
            update(taskId, state -> state.succeeded(report, null));
            log.info("[StoryboardTask] 检查完成: taskId={}, error={}, warn={}",
                    taskId, report.errorCount(), report.warnCount());
        } catch (Throwable e) {
            fail(taskId, e);
        }
    }

    private void runAutofix(String taskId, Long storyboardId, List<ReverseShot> shots, Long modelId) {
        try {
            update(taskId, state -> state.running("检查缺失项", 15));
            AutofixResult result;
            if (storyboardId != null) {
                update(taskId, state -> state.running("正在调用模型补全（约 1-3 分钟）", 30));
                result = autofixService.fixStoryboard(storyboardId, modelId);
            } else {
                update(taskId, state -> state.running("正在调用模型补全（约 1-3 分钟）", 30));
                result = autofixService.fixShots(shots, modelId);
            }
            update(taskId, state -> state.succeeded(result.report(), result));
            log.info("[StoryboardTask] 补全完成: taskId={}, notes={}", taskId, result.notes());
        } catch (Throwable e) {
            fail(taskId, e);
        }
    }

    /**
     * 反推任务：阶段与「已识别镜头数」由模型流式输出实时推进，
     * 关掉弹窗也能在任务中心看到进度。
     * <p>
     * 反推成功后**直接写入项目**（建项目 + 场次 + 镜头），不再要求用户二次点「写入分镜」：
     * 之前的形态是模型跑完结果只存在内存/任务状态里，客户端一断连（代理超时、刷新、关窗）
     * 这几分钟的产出就没了。写入结果一并放回任务状态，前端可直接跳转项目。
     * 代价是反推质量差时会留下项目——这类项目在项目列表里可删，比丢结果可接受。
     */
    private void runReverse(String taskId, ReverseRequest request, Long userId) {
        try {
            update(taskId, state -> state.running("准备参考视频", 5));
            ReverseVideoDtos.ReverseResult result = reverseService.reverseStreaming(
                    request, userId,
                    progress -> update(taskId, state -> state.streaming(
                            progress.stage(), progress.percent(), progress.preview(), progress.draftShots())));
            update(taskId, state -> state.running("正在写入项目", 97));
            // 项目名优先用用户在弹窗里填的；没填就用模型给的名字，再兜底按日期命名
            String projectName = StrUtil.blankToDefault(
                    StrUtil.trimToNull(request.projectName()), StrUtil.trimToNull(result.projectName()));
            String category = StrUtil.blankToDefault(
                    StrUtil.trimToNull(request.category()), StrUtil.trimToNull(result.category()));
            ReverseVideoDtos.ApplyResult applied = reverseService.apply(
                    new ReverseVideoDtos.ApplyRequest(
                            null,
                            projectName,
                            category,
                            request.videoUrl(),
                            null,
                            request.groupId(),
                            // 梗概写进剧本，类型/画风/比例写进项目，缺一样用户进项目都要手补
                            StrUtil.trimToNull(result.videoSummary()),
                            request.projectType(),
                            request.aspectRatio(),
                            request.artStyle(),
                            result.shots()),
                    userId);
            update(taskId, state -> state.succeededWithReverse(result, applied));
            log.info("[StoryboardTask] 反推完成并写入项目: taskId={}, shots={}, projectId={}, sceneId={}",
                    taskId, result.shots().size(), applied.projectId(), applied.storyboardSceneId());
        } catch (Throwable e) {
            fail(taskId, e);
        }
    }

    private void fail(String taskId, Throwable e) {
        String reason = reasonOf(e);
        log.warn("[StoryboardTask] 任务失败: taskId={}, reason={}", taskId, reason, e);
        update(taskId, state -> state.failed(reason));
    }

    /**
     * 把异常翻译成用户可读的原因。
     * <p>
     * 业务异常自带面向用户的文案，直接透出；其他异常取 message，
     * 取不到时给兜底文案，避免前端只显示「失败」而无从判断。
     */
    private String reasonOf(Throwable e) {
        if (e instanceof BusinessException && StrUtil.isNotBlank(e.getMessage())) {
            return e.getMessage();
        }
        String message = e.getMessage();
        if (StrUtil.isBlank(message)) {
            return "任务执行失败（" + e.getClass().getSimpleName() + "），请重试";
        }
        return message;
    }

    private void update(String taskId, java.util.function.UnaryOperator<TaskState> mutation) {
        String key = KEY_PREFIX + taskId;
        String raw = redis.opsForValue().get(key);
        if (StrUtil.isBlank(raw)) {
            log.warn("[StoryboardTask] 任务状态已过期，无法更新: taskId={}", taskId);
            return;
        }
        try {
            StoredTask stored = JSON.readValue(raw, StoredTask.class);
            save(new StoredTask(stored.userId(), mutation.apply(stored.state())));
        } catch (Exception e) {
            log.warn("[StoryboardTask] 任务状态更新失败: taskId={}", taskId, e);
        }
    }

    private void save(StoredTask stored) {
        try {
            redis.opsForValue().set(KEY_PREFIX + stored.state().taskId(),
                    JSON.writeValueAsString(stored), TASK_TTL);
        } catch (Exception e) {
            log.error("[StoryboardTask] 任务状态写入失败: taskId={}", stored.state().taskId(), e);
        }
    }

    /**
     * 落盘结构：任务状态 + 归属人，归属人用于隔离不同用户的任务。
     * <p>
     * 包级可见而非 private，便于单测直接验证 Redis 的序列化往返。
     */
    record StoredTask(Long userId, TaskState state) {
    }
}
