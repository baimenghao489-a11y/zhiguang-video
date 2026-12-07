package com.stonewu.fusion.controller.replica;

import com.stonewu.fusion.common.CommonResult;
import com.stonewu.fusion.service.replica.ReplicaDtos.AdaptRequest;
import com.stonewu.fusion.service.replica.ReplicaDtos.BindElementRequest;
import com.stonewu.fusion.service.replica.ReplicaDtos.ChatMessage;
import com.stonewu.fusion.service.replica.ReplicaDtos.ChatStreamEvent;
import com.stonewu.fusion.service.replica.ReplicaDtos.CreateJobRequest;
import com.stonewu.fusion.service.replica.ReplicaDtos.ElementView;
import com.stonewu.fusion.service.replica.ReplicaDtos.GenerateResult;
import com.stonewu.fusion.service.replica.ReplicaDtos.JobDetail;
import com.stonewu.fusion.service.replica.ReplicaDtos.JobSummary;
import com.stonewu.fusion.service.replica.ReplicaDtos.MaterializeResult;
import com.stonewu.fusion.service.replica.ReplicaDtos.ProgressStream;
import com.stonewu.fusion.service.replica.ReplicaDtos.RenameRequest;
import com.stonewu.fusion.service.replica.ReplicaDtos.SaveConversationRequest;
import com.stonewu.fusion.service.replica.ReplicaService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.List;

import static com.stonewu.fusion.security.SecurityUtils.requireCurrentUserId;

/** 复刻工作台接口。解析是异步任务，其余操作同步。 */
@Tag(name = "参考视频复刻")
@RestController
@RequestMapping("/api/replica")
@RequiredArgsConstructor
public class ReplicaController {

    private final ReplicaService replicaService;

    @Operation(summary = "创建复刻任务")
    @PostMapping("/jobs")
    public CommonResult<JobSummary> create(@RequestBody CreateJobRequest request) {
        return CommonResult.success(replicaService.create(request, requireCurrentUserId()));
    }

    @Operation(summary = "复刻任务列表")
    @GetMapping("/jobs")
    public CommonResult<List<JobSummary>> list() {
        return CommonResult.success(replicaService.list(requireCurrentUserId()));
    }

    @Operation(summary = "复刻任务详情")
    @GetMapping("/jobs/{id}")
    public CommonResult<JobDetail> detail(@PathVariable Long id) {
        return CommonResult.success(replicaService.detail(id, requireCurrentUserId()));
    }

    @Operation(summary = "重命名复刻任务")
    @PutMapping("/jobs/{id}/rename")
    public CommonResult<JobSummary> rename(@PathVariable Long id,
                                           @RequestBody RenameRequest request) {
        return CommonResult.success(replicaService.rename(
                id, request == null ? null : request.getProjectName(), requireCurrentUserId()));
    }

    @Operation(summary = "移动复刻任务到分组（groupId 为空表示移出到未分组）")
    @PutMapping("/jobs/{id}/group")
    public CommonResult<JobSummary> moveToGroup(@PathVariable Long id,
                                                @RequestParam(required = false) Long groupId) {
        return CommonResult.success(replicaService.moveToGroup(id, groupId, requireCurrentUserId()));
    }

    @Operation(summary = "删除复刻任务")
    @DeleteMapping("/jobs/{id}")
    public CommonResult<Void> delete(@PathVariable Long id) {
        replicaService.delete(id, requireCurrentUserId());
        return CommonResult.success(null);
    }

    @Operation(summary = "开始解析参考视频")
    @PostMapping("/jobs/{id}/parse")
    public CommonResult<JobSummary> parse(@PathVariable Long id) {
        return CommonResult.success(replicaService.parse(id, requireCurrentUserId()));
    }

    @Operation(summary = "绑定/解绑可替换要素")
    @PutMapping("/jobs/{id}/elements/{elementId}")
    public CommonResult<ElementView> bind(@PathVariable Long id, @PathVariable Long elementId,
                                          @RequestBody BindElementRequest request) {
        return CommonResult.success(replicaService.bindElement(
                id, elementId, request, requireCurrentUserId()));
    }

    @Operation(summary = "按要素替换生成新剧本")
    @PostMapping("/jobs/{id}/adapt")
    public CommonResult<JobDetail> adapt(@PathVariable Long id,
                                         @RequestBody(required = false) AdaptRequest request) {
        return CommonResult.success(replicaService.adapt(id, request, requireCurrentUserId()));
    }

    @Operation(summary = "对话式改编 SSE 流（思考/正文逐字输出）")
    @PostMapping(value = "/jobs/{id}/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<ChatStreamEvent>> chatStream(@PathVariable Long id,
                                                             @RequestBody(required = false) AdaptRequest request) {
        return replicaService.chatStream(id,
                request == null ? null : request.getInstruction(),
                request == null ? null : request.getImageUrls(),
                requireCurrentUserId());
    }

    @Operation(summary = "按剧本直接逐段生成视频并合成成品")
    @PostMapping("/jobs/{id}/generate")
    public CommonResult<GenerateResult> generate(@PathVariable Long id) {
        return CommonResult.success(replicaService.generate(id, requireCurrentUserId()));
    }

    @Operation(summary = "保存工作台对话消息")
    @PutMapping("/jobs/{id}/conversation")
    public CommonResult<List<ChatMessage>> saveConversation(@PathVariable Long id,
                                                            @RequestBody(required = false) SaveConversationRequest request) {
        return CommonResult.success(replicaService.saveConversation(id, request, requireCurrentUserId()));
    }

    @Operation(summary = "解析/生成过程进度 SSE 流")
    @GetMapping(value = "/jobs/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<ProgressStream>> stream(@PathVariable Long id) {
        return replicaService.streamProgress(id, requireCurrentUserId());
    }

    @Operation(summary = "确认新剧本并物化为项目分镜（旧版工作台保留）")
    @PostMapping("/jobs/{id}/materialize")
    public CommonResult<MaterializeResult> materialize(@PathVariable Long id) {
        return CommonResult.success(replicaService.materialize(id, requireCurrentUserId()));
    }

    @Operation(summary = "采纳新剧本草稿并应用为正式剧本")
    @PostMapping("/jobs/{id}/draft/apply")
    public CommonResult<JobDetail> applyDraft(@PathVariable Long id) {
        return CommonResult.success(replicaService.applyDraft(id, requireCurrentUserId()));
    }

    @Operation(summary = "放弃新剧本草稿")
    @PostMapping("/jobs/{id}/draft/discard")
    public CommonResult<JobDetail> discardDraft(@PathVariable Long id) {
        return CommonResult.success(replicaService.discardDraft(id, requireCurrentUserId()));
    }
}