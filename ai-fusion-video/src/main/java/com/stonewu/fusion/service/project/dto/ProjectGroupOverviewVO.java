package com.stonewu.fusion.service.project.dto;

/**
 * 项目分组的全局计数，供侧边栏直接显示「全部项目 / 未分组」数量。
 *
 * @param totalCount     当前用户可见的项目总数
 * @param ungroupedCount 其中未归入任何分组的项目数
 */
public record ProjectGroupOverviewVO(int totalCount, int ungroupedCount) {
}
