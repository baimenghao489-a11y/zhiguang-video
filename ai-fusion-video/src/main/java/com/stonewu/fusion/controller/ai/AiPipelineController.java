package com.stonewu.fusion.controller.ai;

import com.stonewu.fusion.common.CommonResult;
import com.stonewu.fusion.controller.ai.vo.AiChatReqVO;
import com.stonewu.fusion.controller.ai.vo.AiChatStreamRespVO;
import com.stonewu.fusion.controller.ai.vo.PipelineRunStatusRespVO;
import com.stonewu.fusion.controller.ai.vo.RunningPipelineRunRespVO;
import com.stonewu.fusion.controller.ai.vo.ToolConfirmationReqVO;
import com.stonewu.fusion.controller.ai.vo.ToolConfirmationExpiryReqVO;
import com.stonewu.fusion.service.ai.agentscope.AgentScopePipelineRunService;
import com.stonewu.fusion.service.ai.run.AgentRunQueryService;
import com.stonewu.fusion.service.ai.run.AgentRunReplayService;
import com.stonewu.fusion.service.ai.run.CancellationCoordinator;
import com.stonewu.fusion.service.ai.run.AgentConfirmationService;
import com.stonewu.fusion.service.ai.run.AgentConfirmationExpiryCoordinator;
import com.stonewu.fusion.service.ai.run.PipelineCursorParser;
import com.stonewu.fusion.service.ai.run.model.RunCursor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;

import static com.stonewu.fusion.security.SecurityUtils.requireCurrentUserId;

/** Durable, user-authorized pipeline HTTP and SSE API. */
@Tag(name = "AI Pipeline")
@RestController
@RequestMapping("/api/ai/pipeline")
@RequiredArgsConstructor
public class AiPipelineController {

    /**
     * SSE 心跳间隔。取值低于常见代理/浏览器的空闲超时（一般 60s），
     * 又不至于在正常事件流里插得太密。
     */
    private static final Duration SSE_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);

    private final AgentScopePipelineRunService pipelineRuns;
    private final AgentRunQueryService runQueries;
    private final AgentRunReplayService replayService;
    private final PipelineCursorParser cursorParser;
    private final CancellationCoordinator cancellations;
    private final AgentConfirmationService confirmations;
    private final AgentConfirmationExpiryCoordinator confirmationExpiry;

    @Operation(summary = "启动 Pipeline（SSE 流式）")
    @PostMapping(value = "/run", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AiChatStreamRespVO>> run(
            @RequestBody AiChatReqVO request) {
        long currentUserId = requireCurrentUserId();
        return runQueries.authorizeConversationForStart(
                request.getConversationId(), currentUserId)
                .thenMany(Flux.defer(() -> pipelineRuns.stream(
                        request, currentUserId)))
                .map(this::toSse)
                .transform(this::withHeartbeat);
    }

    @Operation(summary = "继续失败或已取消的 Pipeline")
    @PostMapping(value = "/continue", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AiChatStreamRespVO>> continueFailed(
            @RequestParam String conversationId) {
        long currentUserId = requireCurrentUserId();
        return pipelineRuns.streamContinuation(conversationId, currentUserId)
                .map(this::toSse)
                .transform(this::withHeartbeat);
    }

    @Operation(summary = "取消 Pipeline")
    @PostMapping("/cancel")
    public Mono<CommonResult<Boolean>> cancel(
            @RequestParam(required = false) String runId,
            @RequestParam(required = false) String conversationId) {
        long currentUserId = requireCurrentUserId();
        return runQueries.resolveAuthorizedTarget(
                runId, conversationId, currentUserId)
                .flatMap(run -> cancellations.cancel(
                        run.getRunId(), currentUserId))
                .thenReturn(CommonResult.success(true));
    }

    @Operation(summary = "批准或拒绝等待中的工具调用")
    @PostMapping("/confirm")
    public Mono<CommonResult<Boolean>> confirm(
            @RequestBody ToolConfirmationReqVO request) {
        long currentUserId = requireCurrentUserId();
        return confirmations.respond(request, currentUserId)
                .thenReturn(CommonResult.success(true));
    }

    @Operation(summary = "结束已超时的工具审批")
    @PostMapping("/confirm/expire")
    public Mono<CommonResult<Boolean>> expireConfirmation(
            @RequestBody ToolConfirmationExpiryReqVO request) {
        long currentUserId = requireCurrentUserId();
        return confirmationExpiry.expireAuthorized(
                        request.getRunId(), request.getReplyId(), currentUserId)
                .map(CommonResult::success);
    }

    @Operation(summary = "重连 Pipeline")
    @GetMapping(value = "/reconnect", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AiChatStreamRespVO>> reconnect(
            @RequestParam(required = false) String runId,
            @RequestParam(required = false) String conversationId,
            @RequestParam(required = false) Long afterSequence,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
        long currentUserId = requireCurrentUserId();
        return runQueries.resolveAuthorizedTarget(
                runId, conversationId, currentUserId)
                .flatMapMany(run -> {
                    RunCursor cursor = cursorParser.parse(
                            run.getRunId(), afterSequence, lastEventId);
                    return replayService.replayThenLive(
                            cursor.runId(), cursor.afterSequence())
                            .concatMap(event -> runQueries.project(run, event))
                            .map(this::toSse)
                            .transform(this::withHeartbeat);
                });
    }

    @Operation(summary = "查询 Pipeline 运行状态")
    @GetMapping("/status")
    public Mono<CommonResult<PipelineRunStatusRespVO>> getStatus(
            @RequestParam(required = false) String runId,
            @RequestParam(required = false) String conversationId) {
        long currentUserId = requireCurrentUserId();
        return runQueries.status(runId, conversationId, currentUserId)
                .map(CommonResult::success);
    }

    @Operation(summary = "查询运行中的 Pipeline 列表")
    @GetMapping("/running")
    public Mono<CommonResult<List<RunningPipelineRunRespVO>>> listRunning() {
        long currentUserId = requireCurrentUserId();
        return runQueries.listRunning(currentUserId)
                .map(CommonResult::success);
    }

    private ServerSentEvent<AiChatStreamRespVO> toSse(
            AiChatStreamRespVO event) {
        ServerSentEvent.Builder<AiChatStreamRespVO> builder = ServerSentEvent.<AiChatStreamRespVO>builder(event)
                .event("pipeline-event");
        if (event.getRunId() == null && event.getSequence() == null) {
            return builder.build();
        }
        if (event.getRunId() == null || event.getRunId().isBlank()
                || event.getSequence() == null || event.getSequence() <= 0) {
            throw new IllegalStateException(
                    "Pipeline SSE event has incomplete durable identity");
        } else {
            builder.id(event.getRunId() + ':' + event.getSequence());
        }
        return builder.build();
    }

    /**
     * 给 SSE 流合并心跳帧：超过间隔没有任何事件时，周期性下发一条 comment 帧。
     * <p>
     * 为什么必须做：推理模型纯思考阶段可能几分钟没有任何事件，SSE 变成一条
     * 零流量的空闲连接，会被代理/浏览器按空闲超时掐断——终态事件随之丢失，
     * 前端表现为「思考一直计时、取消停在取消中」（run 在库里早已结束）。
     * comment 帧渲染成 {@code :keepalive}，前端解析器（client.ts）会跳过以
     * {@code :} 开头的行，不会进入事件管道，纯粹用于保活。
     * <p>
     * 实现说明：不能直接 {@code mergeWith(Flux.interval(...))}——interval 永不完成，
     * merge 出的流在主流结束后也完不成，SSE 会永远挂着、终态发不出去。这里用
     * done 信号（complete/error/cancel 任一触发）让心跳流同步终止。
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
