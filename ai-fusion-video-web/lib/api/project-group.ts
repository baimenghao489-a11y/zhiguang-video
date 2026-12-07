import { http } from "./client";

/**
 * 项目分组节点（后端扁平返回，前端按 parentId 组装成树）。
 */
export interface ProjectGroupNode {
  id: number;
  parentId: number | null;
  name: string;
  description: string | null;
  sortOrder: number;
  /** 直接挂在该节点下的项目数 */
  projectCount: number;
  /** 含所有子孙节点的项目数 */
  totalProjectCount: number;
}

/** 侧边栏用的全局计数 */
export interface ProjectGroupOverview {
  totalCount: number;
  ungroupedCount: number;
}

export interface ProjectGroupReq {  id?: number;
  name: string;
  parentId?: number | null;
  description?: string | null;
  sortOrder?: number;
}

export const projectGroupApi = {
  /** 当前用户可见的分组（扁平列表） */
  tree: () => http.get<never, ProjectGroupNode[]>("/api/project/group/tree"),

  /** 全部项目数与未分组项目数 */
  overview: () => http.get<never, ProjectGroupOverview>("/api/project/group/overview"),

  create: (data: ProjectGroupReq) =>
    http.post<never, unknown>("/api/project/group", data),

  /** 重命名 / 调整上级 / 排序 */
  update: (data: ProjectGroupReq) =>
    http.put<never, unknown>("/api/project/group", data),

  /** 删除分组；有子分组或项目时后端拒绝 */
  remove: (id: number) => http.delete<never, void>(`/api/project/group/${id}`),

  /** 移动项目到分组，groupId 为 null 表示移出到未分组 */
  moveProject: (projectId: number, groupId: number | null) =>
    http.put<never, void>("/api/project/group/move", null, {
      params: { projectId, groupId: groupId ?? undefined },
    }),
};
