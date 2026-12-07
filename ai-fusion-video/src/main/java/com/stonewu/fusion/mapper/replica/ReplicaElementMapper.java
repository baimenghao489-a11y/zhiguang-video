package com.stonewu.fusion.mapper.replica;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stonewu.fusion.entity.replica.ReplicaElement;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ReplicaElementMapper extends BaseMapper<ReplicaElement> {

    /**
     * 物理删除某次复刻的全部要素。
     * 重新解析时 element_key 会重复，逻辑删除会和唯一索引 (replica_id, element_key) 冲突。
     */
    @Delete("DELETE FROM afv_replica_element WHERE replica_id = #{replicaId}")
    int deletePhysicallyByReplicaId(@Param("replicaId") Long replicaId);
}
