package com.stonewu.fusion.controller.asset.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 创建资产请求 VO
 */
@Schema(description = "创建资产请求")
@Data
public class AssetCreateReqVO {

    @Schema(description = "所属项目ID，为空表示存入个人共享素材库（跨复刻任务复用）")
    private Long projectId;

    @NotBlank(message = "资产类型不能为空")
    private String type;

    @NotBlank(message = "资产名称不能为空")
    private String name;

    private String description;
    private String coverUrl;
    private String properties;
    private String tags;
    private String aiPrompt;
}
