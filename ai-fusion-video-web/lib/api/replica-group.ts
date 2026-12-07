import { http } from "./client";

/**
 * 复刻分组节点（后端扁平返回，前端按 parentId 组装成树）。
 * 复刻分组与项目分组是两棵独立的树。
 */
export interface ReplicaGroupNode {
  id: number;
  parentId: number | null;
  name: string;
  description: string | null;
  sortOrder: number;
  /** 直接挂在该节点下的复刻任务数 */
  jobCount: number;
  /** 含所有子孙节点的复刻任务数 */
  totalJobCount: number;
}

/** 侧边栏用的全局计数 */
export interface ReplicaGroupOverview {
  totalCount: number;
  ungroupedCount: number;
}

export interface ReplicaGroupReq {
  id?: number;
  name: string;
  parentId?: number | null;
  description?: string | null;
  sortOrder?: number;
}

export const replicaGroupApi = {
  /** 当前用户的复刻分组（扁平列表） */
  tree: () => http.get<never, ReplicaGroupNode[]>("/api/replica/group/tree"),

  /** 全部复刻任务数与未分组任务数 */
  overview: () => http.get<never, ReplicaGroupOverview>("/api/replica/group/overview"),

  create: (data: ReplicaGroupReq) =>
    http.post<never, unknown>("/api/replica/group", data),

  /** 重命名 / 调整上级 / 排序 */
  update: (data: ReplicaGroupReq) =>
    http.put<never, unknown>("/api/replica/group", data),

  /** 删除分组；有子分组或任务时后端拒绝 */
  remove: (id: number) => http.delete<never, void>(`/api/replica/group/${id}`),
};
