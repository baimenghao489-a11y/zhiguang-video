package com.stonewu.fusion.service.ai.reverse;

import java.math.BigDecimal;
import java.util.List;

/**
 * 参考视频反推相关的传输结构。
 * <p>
 * 反推是一次结构化的一次性模型调用：输入视频与约束，输出镜头卡 JSON。
 * 这些结构同时作为 Controller 的请求体和响应体，避免多一层无意义的转换。
 */
public final class ReverseVideoDtos {

    private ReverseVideoDtos() {
    }

    /**
     * 反推请求。
     *
     * @param modelId            用于反推的对话模型 ID，必须已配置 video + url 输入能力
     * @param videoUrl           参考视频的公网 HTTP(S) 地址
     * @param projectName        项目名；任务成功后按此名建项目，留空则由模型根据内容命名
     * @param category           品类提示，如 美妆 / 食品 / 3C，留空则由模型判断
     * @param platform           投放平台或风格倾向，如 抖音自然流 / 千川付费流
     * @param extraRequirement   额外要求，直接进入提示词
     * @param expectedShotCount  期望镜头数，仅作为模型切分的参考上限
     * @param frameRate          传给模型的抽帧率，留空使用模型默认值
     * @param groupId            反推成功后新建项目落入的分组，为空表示未分组
     * @param projectType        新建项目的类型（漫剧/短剧/动画/纪录片/宣传片/MV），为空取默认值
     * @param aspectRatio        新建项目的画面比例（16:9 / 9:16 / 1:1 / 4:3），为空取默认值
     * @param artStyle           新建项目的画风预设 key，为空表示不设置
     */
    public record ReverseRequest(
            Long modelId,
            String videoUrl,
            String projectName,
            String category,
            String platform,
            String extraRequirement,
            Integer expectedShotCount,
            Float frameRate,
            Long groupId,
            String projectType,
            String aspectRatio,
            String artStyle) {
    }

    /**
     * 单个镜头卡。
     *
     * @param sound 声音描述：人声音色、语气与环境音；有台词时必填
     */
    public record ReverseShot(
            Integer index,
            BigDecimal startSec,
            BigDecimal endSec,
            String shotType,
            String cameraAngle,
            String cameraMovement,
            String transition,
            String content,
            String subject,
            String action,
            String context,
            String mood,
            String dialogue,
            String onScreenText,
            String sellingPoint,
            String videoPrompt,
            String negativePrompt,
            String sound,
            String focalLength,
            String cameraEquipment) {
    }

    /**
     * 反推结果。
     */
    public record ReverseResult(
            String projectName,
            String category,
            BigDecimal totalDurationSec,
            String videoSummary,
            List<ReverseShot> shots) {
    }

    /**
     * 反推过程中的流式进度。
     *
     * @param stage       当前阶段的中文说明
     * @param percent     粗粒度进度 0-100
     * @param preview     模型最近输出的片段，已截断
     * @param draftShots  已从输出里识别出的镜头数
     */
    public record ReverseProgress(String stage, int percent, String preview, int draftShots) {
    }

    /**
     * 提示词改写请求。
     *
     * @param modelId    用于改写的对话模型 ID，与反推可不同；纯文本场景可选不支持视频的模型
     * @param instruction 用户的修改要求
     * @param shots      待改写的镜头卡
     */
    public record RefineRequest(
            Long modelId,
            String instruction,
            List<ReverseShot> shots) {
    }

    /**
     * 提示词改写结果。
     *
     * @param shots 改写后的镜头卡，数量与顺序必须与原输入一致
     * @param notes 本次改动的说明；被忽略的要求也写在这里
     */
    public record RefineResult(List<ReverseShot> shots, String notes) {
    }

    /**
     * 写入请求。
     *
     * @param projectId     写入的目标项目；为空时按 projectName 新建项目
     * @param projectName   新建项目时使用；projectId 存在时忽略
     * @param category      项目描述使用的品类
     * @param sourceVideoUrl 反推来源视频地址，记录到项目扩展属性
     * @param sceneHeading  场次标头，留空时自动生成
     * @param videoSummary  模型给出的整片梗概，写入剧本的故事梗概
     * @param projectType   新建项目的类型，为空取默认值；已有 projectId 时忽略
     * @param aspectRatio   新建项目的画面比例，为空取默认值；已有 projectId 时忽略
     * @param artStyle      新建项目的画风 key，为空表示不设置；已有 projectId 时忽略
     * @param shots         用户确认后的镜头卡
     */
    public record ApplyRequest(
            Long projectId,
            String projectName,
            String category,
            String sourceVideoUrl,
            String sceneHeading,
            /** 新建项目时落入的分组，为空表示未分组；已有 projectId 时忽略 */
            Long groupId,
            String videoSummary,
            String projectType,
            String aspectRatio,
            String artStyle,
            List<ReverseShot> shots) {
    }

    /**
     * 写入结果。
     *
     * @param projectId         实际写入的项目 ID
     * @param storyboardId      分镜脚本 ID
     * @param storyboardEpisodeId 分镜集 ID
     * @param storyboardSceneId 分镜场次 ID
     * @param itemCount         写入的镜头条数
     * @param report            写入后立即执行的分镜完整性检查报告
     */
    public record ApplyResult(
            Long projectId,
            Long storyboardId,
            Long storyboardEpisodeId,
            Long storyboardSceneId,
            int itemCount,
            StoryboardCheckDtos.CheckReport report) {
    }
}
