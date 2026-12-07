package com.stonewu.fusion.entity.replica;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.stonewu.fusion.common.BaseEntity;
import lombok.*;

import java.math.BigDecimal;

/** 复刻任务：解析阶段不建项目，确认后才物化。 */
@TableName("afv_replica_job")
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReplicaJob extends BaseEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;
    private Long groupId;
    private Long projectId;
    private Long modelId;
    private String sourceVideoUrl;
    private String sourceVideoName;
    private Long sourceVideoSize;
    private BigDecimal sourceVideoDuration;
    private String sourceVideoCoverUrl;
    private String projectName;
    private String category;
    private String platform;
    private String extraRequirement;
    private String projectType;
    private String aspectRatio;
    private String artStyle;
    private String status;
    private String stage;
    private Integer progress;

    /** 重新解析/成功后要能把上一次的失败原因清掉，因此允许更新为 null。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String errorMessage;

    private Long currentBlueprintId;

    /** 直接生成后的成品视频地址（不再物化项目分镜）。剧本变更后要能清空旧成品。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String resultVideoUrl;

    /** 成品视频封面地址 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String resultCoverUrl;

    /** 逐段生成结果 JSON：[{unitKey,videoUrl,durationSec,status}]。剧本变更后要能清空旧结果。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String generatedSegments;

    /**
     * 对话消息 JSON：[{role,text,at,tone}]。
     * 只通过专用接口整体覆盖，禁止 updateById 顺带写回旧值。
     */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private String conversationJson;
}
