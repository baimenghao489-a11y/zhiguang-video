package com.stonewu.fusion.controller.task;

import com.stonewu.fusion.common.CommonResult;
import com.stonewu.fusion.controller.ai.vo.AiChatStreamRespVO;
import com.stonewu.fusion.entity.ai.AgentConversation;
import com.stonewu.fusion.service.task.TaskStreamService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;

import static com.stonewu.fusion.security.SecurityUtils.requireCurrentUserId;

/**
 * 通用任务流 Controller。
 */
@Tag(name = "任务流")
@RestController
@RequestMapping("/api/task-stream")
@RequiredArgsConstructor
public class TaskStreamController {

    /** SSE 心跳间隔：低于常见代理/浏览器的 60 秒空闲超时，防止纯执行阶段连接被掐断 */
    private static final Duration SSE_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);

    private final TaskStreamService taskStreamService;

    @Operation(summary = "重连任务流（页面刷新后恢复 SSE）")
    @GetMapping(value = "/reconnect", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AiChatStreamRespVO>> reconnect(@RequestParam String taskId) {
        return taskStreamService.reconnect(taskId)
                .map(data -> ServerSentEvent.<AiChatStreamRespVO>builder()
                        .data(data)
                        .build())
                .transform(this::withHeartbeat);
    }

    @Operation(summary = "查询任务流状态")
    @GetMapping("/status")
    public CommonResult<String> getStatus(@RequestParam String taskId) {
        return CommonResult.success(taskStreamService.getStatus(taskId));
    }

    @Operation(summary = "查询运行中的任务流列表")
    @GetMapping("/running")
    public CommonResult<List<AgentConversation>> listRunning() {
        Long userId = requireCurrentUserId();
        return CommonResult.success(taskStreamService.listRunning(userId));
    }

    /**
     * 纯执行阶段（如视频合成下载/拼接期间）任务流可能长时间无下行数据，
     * 每 15 秒下发一条注释帧保活。注释帧被前端解析器忽略，不污染事件流。
     * 心跳流通过 done 信号随主流终止（complete/error/cancel 任一触发），
     * 避免 merge 出的流在主流结束后仍不完成导致 SSE 挂死。
     */
    private Flux<ServerSentEvent<AiChatStreamRespVO>> withHeartbeat(
            Flux<ServerSentEvent<AiChatStreamRespVO>> source) {
        Sinks.Empty<Void> done = Sinks.empty();
        Flux<ServerSentEvent<AiChatStreamRespVO>> watched = source
                .doOnComplete(() -> done.tryEmitEmpty())
                .doOnError(done::tryEmitError)
                .doOnCancel(() -> done.tryEmitEmpty());
        Flux<ServerSentEvent<AiChatStreamRespVO>> heartbeat = Flux
                .interval(SSE_HEARTBEAT_INTERVAL)
                .map(tick -> ServerSentEvent.<AiChatStreamRespVO>builder()
                        .comment("keepalive")
                        .build())
                .takeUntilOther(done.asMono());
        return watched.mergeWith(heartbeat);
    }
}
