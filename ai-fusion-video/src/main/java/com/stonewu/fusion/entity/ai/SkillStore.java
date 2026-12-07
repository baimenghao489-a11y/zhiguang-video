package com.stonewu.fusion.entity.ai;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.stonewu.fusion.common.BaseEntity;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

@TableName("afv_skill_store")
@Data
@EqualsAndHashCode(callSuper = true)
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SkillStore extends BaseEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 商店唯一标识 */
    private String skillId;

    /** skill 调用名（对应 frontmatter.name） */
    private String name;

    /** 显示名称 */
    private String displayName;

    /** 简短描述 */
    private String description;

    /** 分类 */
    private String category;

    /** 标签，逗号分隔 */
    private String tags;

    /** emoji 图标 */
    private String icon;

    /** 作者 */
    private String author;

    /** 版本号 */
    private String version;

    /** 来源类型：GITHUB / LOCAL / HTTP_ZIP */
    private String sourceType;

    /** 下载地址 */
    private String sourceUrl;

    /** zip 内子路径 */
    private String subPath;

    /** 是否包含 scripts/ */
    private Boolean hasScripts;

    /** 是否包含 references/ */
    private Boolean hasReferences;

    /** 是否包含 assets/ */
    private Boolean hasAssets;

    /** 状态：0-下架 1-上架 */
    private Integer status;

    /** 排序权重 */
    private Integer sortOrder;

    /** 逻辑删除隔离标识 */
    private Long deletedId = 0L;
}
