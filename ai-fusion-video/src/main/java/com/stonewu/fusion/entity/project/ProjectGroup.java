package com.stonewu.fusion.entity.project;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.stonewu.fusion.common.BaseEntity;
import com.stonewu.fusion.common.handler.JsonbTypeHandler;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

/**
 * 项目分组（树形层级）
 * <p>
 * 用于承载「品类 / 系列」这类用户自定义的层级，项目通过 {@code groupId} 挂在任意节点下。
 * 分组本身不参与授权，权限仍按项目计算。
 */
@TableName(value = "afv_project_group", autoResultMap = true)
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProjectGroup extends BaseEntity {

    /** 主键ID，自增 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 父分组ID，null 表示顶层 */
    private Long parentId;

    /** 分组名称，由用户自定义 */
    private String name;

    /** 分组说明 */
    private String description;

    /** 同级排序，升序 */
    @Builder.Default
    private Integer sortOrder = 0;

    /** 拥有者类型：1-个人 2-团队 */
    private Integer ownerType;

    /** 拥有者ID，关联用户或团队 */
    private Long ownerId;

    /** 扩展配置 JSON */
    @TableField(typeHandler = JsonbTypeHandler.class)
    private String properties;
}
