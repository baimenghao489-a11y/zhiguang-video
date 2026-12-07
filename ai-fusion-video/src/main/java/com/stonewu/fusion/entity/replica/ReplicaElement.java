package com.stonewu.fusion.entity.replica;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.stonewu.fusion.common.BaseEntity;
import com.stonewu.fusion.common.handler.JsonbTypeHandler;
import lombok.*;

/** 从原片识别出的可替换要素，以及用户选择的替换资产。 */
@TableName(value = "afv_replica_element", autoResultMap = true)
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReplicaElement extends BaseEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long replicaId;
    private Long blueprintId;
    private String elementKey;
    private String type;
    private String name;
    private String description;

    @TableField(typeHandler = JsonbTypeHandler.class)
    private String visualSpecJson;

    private String importance;
    private Boolean replaceRecommended;

    @TableField(typeHandler = JsonbTypeHandler.class)
    private String occurrencesJson;

    private String status;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long assetId;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long assetItemId;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String assetName;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String assetCoverUrl;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String assetItemImageUrl;

    private String bindingSource;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String bindingNote;
}
