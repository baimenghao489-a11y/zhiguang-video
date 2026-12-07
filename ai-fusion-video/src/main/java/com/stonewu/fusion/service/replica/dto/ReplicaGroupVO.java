package com.stonewu.fusion.service.replica.dto;

/**
 * 复刻分组节点，供前端组装成树。
 *
 * @param id             分组ID
 * @param parentId       父分组ID，null 表示顶层
 * @param name           分组名称（用户自定义）
 * @param description    分组说明
 * @param sortOrder      同级排序，升序
 * @param jobCount       直接挂在该节点下的复刻任务数
 * @param totalJobCount  含所有子孙节点的复刻任务数，用于折叠状态下展示
 */
public record ReplicaGroupVO(
        Long id,
        Long parentId,
        String name,
        String description,
        Integer sortOrder,
        int jobCount,
        int totalJobCount) {
}
