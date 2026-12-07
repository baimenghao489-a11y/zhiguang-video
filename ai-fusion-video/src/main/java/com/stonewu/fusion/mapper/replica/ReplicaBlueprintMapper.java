package com.stonewu.fusion.mapper.replica;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stonewu.fusion.entity.replica.ReplicaBlueprint;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ReplicaBlueprintMapper extends BaseMapper<ReplicaBlueprint> {

    /**
     * 物理删除某复刻任务指定阶段（如 draft）的蓝图。
     * 草稿是临时产物：逻辑删除会占住唯一索引 (replica_id, stage, version)，
     * 导致重新生成草稿时 nextVersion 回到 1 而插入冲突（DuplicateKey）。
     */
    @Delete("DELETE FROM afv_replica_blueprint WHERE replica_id = #{replicaId} AND stage = #{stage}")
    int deletePhysicallyByStage(@Param("replicaId") Long replicaId, @Param("stage") String stage);
}
