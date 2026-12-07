package com.stonewu.fusion.entity.replica;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.stonewu.fusion.common.BaseEntity;
import com.stonewu.fusion.common.handler.JsonbTypeHandler;
import lombok.*;

import java.math.BigDecimal;

/** 复刻蓝图版本：original / adapted / final。 */
@TableName(value = "afv_replica_blueprint", autoResultMap = true)
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReplicaBlueprint extends BaseEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long replicaId;
    private Integer version;
    private String stage;
    private Integer parentVersion;
    private String summary;
    private BigDecimal totalDurationSec;
    private Integer nodeCount;

    @TableField(typeHandler = JsonbTypeHandler.class)
    private String structureJson;

    private String checksum;
    private Long createdBy;
}
