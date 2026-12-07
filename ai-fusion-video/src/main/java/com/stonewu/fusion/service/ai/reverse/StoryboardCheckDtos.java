package com.stonewu.fusion.service.ai.reverse;

import java.util.List;

/**
 * 分镜完整性检查的传输结构。
 * <p>
 * 检查结果按「镜头 → 问题」组织，每条问题都带字段名、严重级别与补救建议，
 * 目的是让用户不必再通过对话追问「这里是不是漏了」，而是直接看到缺什么、怎么补。
 */
public final class StoryboardCheckDtos {

    /** 阻塞级：缺这一项，视频生成结果一定不对，必须先修。 */
    public static final String SEVERITY_ERROR = "error";

    /** 警告级：不阻塞生成，但会明显降低成片质量。 */
    public static final String SEVERITY_WARN = "warn";

    /** 建议级：补充后更完整，属于加分项。 */
    public static final String SEVERITY_INFO = "info";

    private StoryboardCheckDtos() {
    }

    /**
     * 单条检查问题。
     *
     * @param field      字段名，与分镜实体字段一致，便于前端定位
     * @param label      字段中文名
     * @param severity   严重级别，取 error / warn / info
     * @param message    问题说明，必须具体到「缺什么」
     * @param suggestion 补救建议，可直接照着改
     */
    public record Issue(
            String field,
            String label,
            String severity,
            String message,
            String suggestion) {
    }

    /**
     * 单个镜头的检查结果。
     *
     * @param itemId     分镜条目 ID；未入库的镜头卡为空
     * @param shotNumber 镜号
     * @param summary    画面摘要，便于定位
     * @param issues     该镜头的问题清单，已按严重级别排序
     */
    public record ShotCheck(
            Long itemId,
            String shotNumber,
            String summary,
            List<Issue> issues) {
    }

    /**
     * 整体检查报告。
     *
     * @param storyboardId        分镜 ID；按镜头卡检查时为空
     * @param totalShots          镜头总数
     * @param passShots           无 error 的镜头数
     * @param errorCount          error 级问题总数
     * @param warnCount           warn 级问题总数
     * @param infoCount           info 级问题总数
     * @param readyForGeneration  是否可以直接进入批量视频生成（无 error 即 true）
     * @param shots               逐镜头结果
     * @param globalIssues        不针对单个镜头的问题，如缺台词整体、缺场次
     */
    public record CheckReport(
            Long storyboardId,
            int totalShots,
            int passShots,
            int errorCount,
            int warnCount,
            int infoCount,
            boolean readyForGeneration,
            List<ShotCheck> shots,
            List<Issue> globalIssues) {
    }

    /**
     * 按分镜检查的请求。
     *
     * @param storyboardId 分镜 ID；与 shots 二选一
     * @param shots        待检查的镜头卡（尚未写入分镜时使用）
     */
    public record CheckRequest(Long storyboardId, List<ReverseVideoDtos.ReverseShot> shots) {
    }

    /**
     * 自动补全请求。
     *
     * @param modelId      用于补全的对话模型；留空使用默认模型
     * @param storyboardId 分镜 ID；与 shots 二选一
     * @param shots        待补全的镜头卡
     * @param onlySeverity 只补全该级别及以上，默认 error
     */
    public record AutofixRequest(
            Long modelId,
            Long storyboardId,
            List<ReverseVideoDtos.ReverseShot> shots,
            String onlySeverity) {
    }

    /**
     * 自动补全结果。
     *
     * @param shots   补全后的镜头卡，数量与顺序与输入一致
     * @param report  补全后的复检报告
     * @param notes   本次补全的说明，含未能自动解决的项
     */
    public record AutofixResult(
            List<ReverseVideoDtos.ReverseShot> shots,
            CheckReport report,
            String notes) {
    }
}
