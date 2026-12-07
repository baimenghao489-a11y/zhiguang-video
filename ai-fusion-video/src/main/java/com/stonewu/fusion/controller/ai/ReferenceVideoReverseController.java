package com.stonewu.fusion.controller.ai;

import cn.hutool.core.util.StrUtil;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.common.CommonResult;
import com.stonewu.fusion.service.ai.reverse.ReferenceVideoReverseService;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ApplyRequest;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ApplyResult;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.RefineRequest;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ReverseRequest;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.AutofixRequest;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.CheckRequest;
import com.stonewu.fusion.service.ai.reverse.StoryboardTaskDtos.TaskState;
import com.stonewu.fusion.service.ai.reverse.StoryboardTaskDtos.TaskSubmitResult;
import com.stonewu.fusion.service.ai.reverse.StoryboardTaskService;
import com.stonewu.fusion.service.project.ProjectGroupService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import static com.stonewu.fusion.security.SecurityUtils.requireCurrentUserId;

/**
 * 参考视频反推 Controller。
 * <p>
 * 反推与改写是一次性的结构化模型调用，耗时较长，统一在弹性线程池执行，
 * 不占用 Web 请求线程；写入接口是同步事务。
 * <p>
 * 完整性检查与自动补全改为异步任务：提交返回 taskId，前端轮询任务状态。
 * 补全要等模型返回，可能数分钟，同步接口会让请求长时间挂起，
 * 失败时也只剩一个笼统的报错。
 */
@Tag(name = "参考视频反推")
@RestController
@RequestMapping("/api/ai/reverse")
@RequiredArgsConstructor
@Slf4j
public class ReferenceVideoReverseController {

    private final ReferenceVideoReverseService reverseService;
    private final StoryboardTaskService taskService;
    private final ProjectGroupService projectGroupService;

    @Operation(summary = "反推参考视频，生成镜头卡")
    @PostMapping("/storyboard")
    public Mono<ResponseEntity<CommonResult<?>>> reverse(@RequestBody ReverseRequest request) {
        long userId = requireCurrentUserId();
        return reverseService.reverse(request, userId)
                .map(result -> ResponseEntity.<CommonResult<?>>ok(CommonResult.success(result)))
                .onErrorResume(error -> Mono.just(failure("反推", error)));
    }

    /**
     * 提交反推任务。
     * <p>
     * 反推要等模型下载视频、抽帧、逐镜头输出，常见几十秒到数分钟，
     * 同步接口在此期间只能转圈，失败也只剩一个笼统报错。改成任务后
     * 提交即返回 taskId，通过 {@code GET /tasks/{taskId}} 可以看到
     * 当前阶段、进度、以及模型正在写的镜头片段。
     */
    @Operation(summary = "提交参考视频反推任务，返回 taskId")
    @PostMapping("/storyboard/tasks")
    public CommonResult<TaskSubmitResult> submitReverse(@RequestBody ReverseRequest request) {
        long userId = requireCurrentUserId();
        // 反推成功后会自动建项目，分组归属要在这里就校验，不然可以往别人的分组里塞项目
        if (request != null && request.groupId() != null
                && !projectGroupService.canAccessGroup(request.groupId(), userId)) {
            throw new BusinessException(403, "分组不存在或无权访问");
        }
        return CommonResult.success(taskService.submitReverse(request, userId));
    }

    @Operation(summary = "按自然语言要求改写镜头提示词")
    @PostMapping("/refine")
    public Mono<ResponseEntity<CommonResult<?>>> refine(@RequestBody RefineRequest request) {
        return reverseService.refine(request)
                .map(result -> ResponseEntity.<CommonResult<?>>ok(CommonResult.success(result)))
                .onErrorResume(error -> Mono.just(failure("改写", error)));
    }

    /**
     * 把 Reactive 流里的异常转成带原因的响应。
     * <p>
     * 反推跑在弹性线程池里，异常从 Mono 的错误信号返回，前端只会看到一个
     * 没有任何说明的 500，既不知道是模型超时还是输出解析失败。这里统一转成
     * 业务码 + 原始信息，同时把堆栈写进服务端日志。
     */
    private ResponseEntity<CommonResult<?>> failure(String action, Throwable error) {
        if (error instanceof BusinessException business) {
            log.warn("[参考视频{}] 失败: code={}, message={}",
                    action, business.getCode(), business.getMessage());
            HttpStatus status = HttpStatus.resolve(business.getCode());
            if (status == null || !status.isError()) {
                status = HttpStatus.INTERNAL_SERVER_ERROR;
            }
            return ResponseEntity.status(status)
                    .body(CommonResult.error(business.getCode(), business.getMessage()));
        }
        log.error("[参考视频{}] 未预期异常", action, error);
        String detail = StrUtil.blankToDefault(error.getMessage(), error.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(CommonResult.error(500, action + "失败: " + detail));
    }

    @Operation(summary = "把镜头卡写入项目与分镜")
    @PostMapping("/apply")
    public CommonResult<ApplyResult> apply(@RequestBody ApplyRequest request) {
        Long userId = requireCurrentUserId();
        // 新建项目时的分组归属需要校验可见性，不然可以往别人的分组里塞项目
        if (request.projectId() == null
                && request.groupId() != null
                && !projectGroupService.canAccessGroup(request.groupId(), userId)) {
            throw new BusinessException("分组不存在或无权访问");
        }
        return CommonResult.success(reverseService.apply(request, userId));
    }

    /**
     * 提交完整性检查任务。
     * <p>
     * storyboardId 与 shots 二选一：前者检查已落库的分镜，后者检查编辑中的镜头卡。
     * 纯规则计算，通常毫秒级完成，但仍走任务通道，让前端只有一个轮询模型。
     */
    @Operation(summary = "提交分镜完整性检查任务，返回 taskId")
    @PostMapping("/check/tasks")
    public CommonResult<TaskSubmitResult> submitCheck(@RequestBody CheckRequest request) {
        return CommonResult.success(taskService.submitCheck(request, requireCurrentUserId()));
    }

    /**
     * 提交自动补全任务。
     * <p>
     * 只补缺失字段，不改已写内容；全部通过时不产生模型调用。
     */
    @Operation(summary = "提交分镜自动补全任务，返回 taskId")
    @PostMapping("/autofix/tasks")
    public CommonResult<TaskSubmitResult> submitAutofix(@RequestBody AutofixRequest request) {
        return CommonResult.success(taskService.submitAutofix(request, requireCurrentUserId()));
    }

    /**
     * 查询任务状态。任务保留 30 分钟，过期返回 404。
     */
    @Operation(summary = "查询检查/补全任务状态")
    @GetMapping("/tasks/{taskId}")
    public CommonResult<TaskState> getTask(@PathVariable String taskId) {
        return CommonResult.success(taskService.getTask(taskId, requireCurrentUserId()));
    }
}
