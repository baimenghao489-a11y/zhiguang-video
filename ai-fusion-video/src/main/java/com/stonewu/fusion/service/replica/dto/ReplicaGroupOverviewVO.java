package com.stonewu.fusion.service.replica.dto;

/**
 * 复刻分组的全局计数，供侧边栏直接显示「全部复刻 / 未分组」数量。
 *
 * @param totalCount     当前用户的复刻任务总数
 * @param ungroupedCount 其中未归入任何分组的复刻任务数
 */
public record ReplicaGroupOverviewVO(int totalCount, int ungroupedCount) {
}
