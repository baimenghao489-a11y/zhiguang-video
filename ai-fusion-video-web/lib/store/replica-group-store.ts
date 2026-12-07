"use client";

import { create } from "zustand";
import {
  replicaGroupApi,
  type ReplicaGroupNode,
  type ReplicaGroupOverview,
  type ReplicaGroupReq,
} from "@/lib/api/replica-group";

/**
 * 复刻分组的共享数据源。
 * <p>
 * 分组树显示在全局侧边栏，复刻任务卡片又要用同一份分组做「移动到分组」，
 * 两处各拉一次接口会带来漂移，所以统一放在这里，并用 version 让页面订阅变更后刷新列表。
 */
interface ReplicaGroupStore {
  groups: ReplicaGroupNode[];
  overview: ReplicaGroupOverview;
  loading: boolean;
  /** 数据版本号，每次成功刷新自增 */
  version: number;
  fetch: (force?: boolean) => Promise<void>;
  create: (req: ReplicaGroupReq) => Promise<void>;
  update: (req: ReplicaGroupReq) => Promise<void>;
  remove: (id: number) => Promise<void>;
}

const EMPTY_OVERVIEW: ReplicaGroupOverview = { totalCount: 0, ungroupedCount: 0 };

let inflight: Promise<void> | null = null;

export const useReplicaGroupStore = create<ReplicaGroupStore>((set, get) => ({
  groups: [],
  overview: EMPTY_OVERVIEW,
  loading: false,
  version: 0,

  fetch: async (force = false) => {
    if (inflight) return inflight;
    if (!force && get().version > 0) return;
    set({ loading: true });
    inflight = (async () => {
      try {
        const [treeResult, overviewResult] = await Promise.allSettled([
          replicaGroupApi.tree(),
          replicaGroupApi.overview(),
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
    await replicaGroupApi.create(req);
    await get().fetch(true);
  },

  update: async (req) => {
    await replicaGroupApi.update(req);
    await get().fetch(true);
  },

  remove: async (id) => {
    await replicaGroupApi.remove(id);
    await get().fetch(true);
  },
}));
