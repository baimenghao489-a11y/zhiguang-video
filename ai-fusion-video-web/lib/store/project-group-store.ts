"use client";

import { create } from "zustand";
import {
  projectGroupApi,
  type ProjectGroupNode,
  type ProjectGroupOverview,
  type ProjectGroupReq,
} from "@/lib/api/project-group";

/**
 * 项目分组的共享数据源。
 * <p>
 * 分组树显示在全局侧边栏，项目卡片又要用同一份分组做「移动到分组」，
 * 两处各拉一次接口会带来「侧边栏新建了分组、卡片下拉里没有」这类漂移，
 * 所以统一放在这里，并用 version 让页面订阅变更后刷新项目列表。
 */
interface ProjectGroupStore {
  groups: ProjectGroupNode[];
  overview: ProjectGroupOverview;
  loading: boolean;
  /** 数据版本号，每次成功刷新自增，页面据此重新拉项目列表 */
  version: number;
  /** 首次挂载与显式刷新共用；并发调用会复用同一个请求 */
  fetch: (force?: boolean) => Promise<void>;
  create: (req: ProjectGroupReq) => Promise<void>;
  update: (req: ProjectGroupReq) => Promise<void>;
  remove: (id: number) => Promise<void>;
  moveProject: (projectId: number, groupId: number | null) => Promise<void>;
}

const EMPTY_OVERVIEW: ProjectGroupOverview = { totalCount: 0, ungroupedCount: 0 };

let inflight: Promise<void> | null = null;

export const useProjectGroupStore = create<ProjectGroupStore>((set, get) => ({
  groups: [],
  overview: EMPTY_OVERVIEW,
  loading: false,
  version: 0,

  fetch: async (force = false) => {
    if (inflight) return inflight;
    // 已经加载过就不重复请求，除非调用方要求刷新
    if (!force && get().version > 0) return;
    set({ loading: true });
    inflight = (async () => {
      try {
        // 树是主体，计数只是角标：计数接口异常时保留旧值，别让整棵树消失
        const [treeResult, overviewResult] = await Promise.allSettled([
          projectGroupApi.tree(),
          projectGroupApi.overview(),
        ]);
        if (treeResult.status === "rejected") throw treeResult.reason;
        set((state) => ({
          groups: treeResult.value,
          overview: overviewResult.status === "fulfilled" ? overviewResult.value : state.overview,
          loading: false,
          version: state.version + 1,
        }));
      } catch (error) {
        set({ loading: false });
        throw error;
      } finally {
        inflight = null;
      }
    })();
    return inflight;
  },

  create: async (req) => {
    await projectGroupApi.create(req);
    await get().fetch(true);
  },

  update: async (req) => {
    await projectGroupApi.update(req);
    await get().fetch(true);
  },

  remove: async (id) => {
    await projectGroupApi.remove(id);
    await get().fetch(true);
  },

  moveProject: async (projectId, groupId) => {
    await projectGroupApi.moveProject(projectId, groupId);
    await get().fetch(true);
  },
}));
