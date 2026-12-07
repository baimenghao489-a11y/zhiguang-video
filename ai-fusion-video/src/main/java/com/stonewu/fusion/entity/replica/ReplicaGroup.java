package com.stonewu.fusion.entity.replica;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.stonewu.fusion.common.BaseEntity;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

/**
 * 复刻任务分组（树形层级）。
 * <p>
 * 复刻工作台独立成树，不复用项目分组表：任务通过 {@code groupId} 挂在任意节点下，
 * 归属于单个用户，不参与团队授权。
 */
@TableName("afv_replica_group")
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReplicaGroup extends BaseEntity {

    /** 主键ID，自增 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 拥有者用户ID */
    private Long userId;

    /** 父分组ID，null 表示顶层 */
    private Long parentId;

    /** 分组名称，由用户自定义 */
    private String name;

    /** 分组说明 */
    private String description;

    /** 同级排序，升序 */
    @Builder.Default
    private Integer sortOrder = 0;
}
