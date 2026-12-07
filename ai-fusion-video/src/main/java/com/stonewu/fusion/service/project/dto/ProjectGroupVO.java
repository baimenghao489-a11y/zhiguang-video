package com.stonewu.fusion.service.project.dto;

/**
 * 项目分组节点，供前端组装成树。
 *
 * @param id                分组ID
 * @param parentId          父分组ID，null 表示顶层
 * @param name              分组名称（用户自定义）
 * @param description       分组说明
 * @param sortOrder         同级排序，升序
 * @param projectCount      直接挂在该节点下的项目数
 * @param totalProjectCount 含所有子孙节点的项目数，用于折叠状态下展示
 */
public record ProjectGroupVO(
        Long id,
        Long parentId,
        String name,
        String description,
        Integer sortOrder,
        int projectCount,
        int totalProjectCount) {
}
