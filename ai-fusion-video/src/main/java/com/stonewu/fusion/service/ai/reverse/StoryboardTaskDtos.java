package com.stonewu.fusion.service.ai.reverse;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * 分镜检查 / 补全 / 反推任务的状态结构。
 * <p>
 * 这三类任务都可能走到模型调用（反推数分钟），因此不占着请求连接同步等待，
 * 而是提交即返回 taskId，前端按 taskId 轮询。状态机固定四态：
 * {@code pending → running → succeeded | failed}，不存在其他迁移。
 */
public final class StoryboardTaskDtos {

    /** 纯规则完整性检查。 */
    public static final String KIND_CHECK = "check";

    /** 缺失项自动补全，可能调用模型。 */
    public static final String KIND_AUTOFIX = "autofix";

    /** 参考视频反推，调用多模态模型拆镜头。 */
    public static final String KIND_REVERSE = "reverse";

    /** 已创建，等待执行线程。 */
    public static final String STATUS_PENDING = "pending";

    /** 执行中，{@code stage} 与 {@code progress} 有意义。 */
    public static final String STATUS_RUNNING = "running";

    /** 执行成功，{@code report} / {@code autofix} / {@code reverse} 按任务类型填充。 */
    public static final String STATUS_SUCCEEDED = "succeeded";

    /** 执行失败，{@code error} 为可直接展示给用户的原因。 */
    public static final String STATUS_FAILED = "failed";

    private StoryboardTaskDtos() {
    }

    /**
     * 提交结果。
     *
     * @param taskId 任务 ID，用于轮询
     */
    public record TaskSubmitResult(String taskId) {
    }

    /**
     * 任务当前状态。
     *
     * @param taskId         任务 ID
     * @param kind           check / autofix / reverse
     * @param storyboardId   目标任务的分镜 ID；检查编辑中镜头卡、反推时为空
     * @param status         pending / running / succeeded / failed
     * @param stage          当前阶段的中文说明，便于前端直接展示
     * @param progress       进度百分比 0-100，粗粒度，仅用于给用户时间预期
     * @param preview        模型最近输出的片段（截断），用于反推时展示「正在写什么」
     * @param draftShotCount 已从模型输出里识别出的镜头数，反推时有意义
     * @param report         检查报告；check 任务成功后一定有值
     * @param autofix        补全结果；autofix 任务成功后一定有值
     * @param reverse        反推结果；reverse 任务成功后一定有值
     * @param apply          反推结果的落库结果（项目/场次/镜头数/检查报告）；reverse 任务成功后一定有值
     * @param error          失败原因；仅 failed 时有值
     * @param createdAt      创建时间戳（毫秒）
     * @param updatedAt      最近更新时间戳（毫秒）
     */
    public record TaskState(
            String taskId,
            String kind,
            Long storyboardId,
            String status,
            String stage,
            int progress,
            String preview,
            Integer draftShotCount,
            StoryboardCheckDtos.CheckReport report,
            StoryboardCheckDtos.AutofixResult autofix,
            ReverseVideoDtos.ReverseResult reverse,
            ReverseVideoDtos.ApplyResult apply,
            String error,
            long createdAt,
            long updatedAt) {

        /** 是否已经结束（成功或失败），前端据此停止轮询。仅服务内部与后端判定使用。 */
        @JsonIgnore
        public boolean finished() {
            return STATUS_SUCCEEDED.equals(status) || STATUS_FAILED.equals(status);
        }

        TaskState running(String nextStage, int nextProgress) {
            return new TaskState(taskId, kind, storyboardId, STATUS_RUNNING, nextStage, nextProgress,
                    preview, draftShotCount, report, autofix, reverse, apply, null,
                    createdAt, System.currentTimeMillis());
        }

        /** 执行中带流式片段：反推时用于显示「已识别 N 个镜头」与最近输出的尾巴。 */
        TaskState streaming(String nextStage, int nextProgress, String nextPreview, Integer nextDraftShotCount) {
            return new TaskState(taskId, kind, storyboardId, STATUS_RUNNING, nextStage, nextProgress,
                    nextPreview, nextDraftShotCount, report, autofix, reverse, apply, null,
                    createdAt, System.currentTimeMillis());
        }

        TaskState succeeded(StoryboardCheckDtos.CheckReport nextReport,
                            StoryboardCheckDtos.AutofixResult nextAutofix) {
            return new TaskState(taskId, kind, storyboardId, STATUS_SUCCEEDED, "完成", 100,
                    preview, draftShotCount, nextReport, nextAutofix, null, null, null,
                    createdAt, System.currentTimeMillis());
        }

        /** 反推成功：镜头卡 + 写入结果一起返回，前端据此直接跳项目。 */
        TaskState succeededWithReverse(ReverseVideoDtos.ReverseResult nextReverse,
                                       ReverseVideoDtos.ApplyResult nextApply) {
            int shots = nextReverse == null || nextReverse.shots() == null ? 0 : nextReverse.shots().size();
            return new TaskState(taskId, kind, storyboardId, STATUS_SUCCEEDED, "完成", 100,
                    null, shots, report, autofix, nextReverse, nextApply, null,
                    createdAt, System.currentTimeMillis());
        }

        TaskState failed(String reason) {
            return new TaskState(taskId, kind, storyboardId, STATUS_FAILED, "失败", progress,
                    preview, draftShotCount, report, autofix, reverse, apply, reason,
                    createdAt, System.currentTimeMillis());
        }
    }
}
