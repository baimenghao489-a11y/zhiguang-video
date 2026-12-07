package com.stonewu.fusion.controller.replica.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 创建/更新复刻分组请求。
 */
@Schema(description = "复刻分组请求")
@Data
public class ReplicaGroupReqVO {

    @Schema(description = "分组ID，更新时必填")
    private Long id;

    @NotBlank(message = "分组名称不能为空")
    @Schema(description = "分组名称，用户自定义")
    private String name;

    @Schema(description = "父分组ID，为空表示顶层")
    private Long parentId;

    @Schema(description = "分组说明")
    private String description;

    @Schema(description = "同级排序，升序")
    private Integer sortOrder;
}
