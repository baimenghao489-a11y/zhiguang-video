"use client";

import { create } from "zustand";
import {
  reverseVideoApi,
  type ApplyResult,
  type AutofixResult,
  type CheckReport,
  type ReverseResult,
  type StoryboardTaskKind,
  type StoryboardTaskState,
} from "@/lib/api/reference-reverse";
import { getApiErrorMessage } from "@/lib/api/api-error";
import { usePipelineStore } from "@/lib/store/pipeline-store";

/** 轮询间隔。检查通常几百毫秒内完成，900ms 既不会刷屏也不会让用户等太久。 */
const POLL_INTERVAL_MS = 900;

/**
 * 轮询上限。补全会调用模型，实测单次可达数分钟，这里给到 15 分钟；
 * 超过则视为异常，避免页面无限轮询下去。
 */
const MAX_POLL_MS = 15 * 60 * 1000;

/** 连续轮询失败上限：偶发网络抖动不立刻判死，连续超限才停止。 */
const MAX_CONSECUTIVE_POLL_ERRORS = 5;

/**
 * 「写入分镜」跨页交接标记：值为 projectId。
 * <p>
 * 反推弹窗写入分镜后要跳到分镜页，若有阻塞项希望落地即打开检查面板；
 * App Router 的 push 无法携带状态，用 sessionStorage 传一次性意图。
 */
export const STORYBOARD_CHECK_PENDING_KEY = "storyboard-check-pending";

export type StoryboardTaskStatus = "submitting" | "running" | "succeeded" | "failed";

/**
 * 一条分镜检查/补全任务的前端记录。
 * <p>
 * 与后端 `StoryboardTaskState` 的区别：多一个 `key`（任务中心里的本地 id）和
 * `scope`（哪个界面在订阅它），这样页面和弹窗都能拿到同一份进度。
 */
export interface StoryboardTaskRecord {
  /** 任务中心里的本地任务 id，用于更新铃铛面板里的进度与结论 */
  key: string;
  /** 后端任务 id；提交完成前为 null */
  taskId: string | null;
  /** 订阅标识，如 `storyboard:12`；同一 scope 只保留最近一条 */
  scope: string;
  kind: StoryboardTaskKind;
  storyboardId: number | null;
  status: StoryboardTaskStatus;
  stage: string | null;
  progress: number;
  /** 模型最近输出的片段；反推运行中用于展示「正在写哪个镜头」 */
  preview: string | null;
  /** 已识别出的镜头数；反推运行中用于展示进度感 */
  draftShotCount: number | null;
  report: CheckReport | null;
  autofix: AutofixResult | null;
  /** 反推结果；反推成功后有值 */
  reverse: ReverseResult | null;
  /** 反推结果的落库结果；反推成功后有值，前端据此跳项目 */
  apply: ApplyResult | null;
  error: string;
  startedAt: number;
  finishedAt: number | null;
}

export interface StartStoryboardTaskOptions {
  scope: string;
  kind: StoryboardTaskKind;
  storyboardId?: number | null;
  /** 任务中心里用于定位来源项目；视频反推入口没有项目，传 null */
  projectId?: number | null;
  /** 任务中心列表里显示的名称 */
  label: string;
  /** 提交函数，返回后端任务 id */
  submit: () => Promise<{ taskId: string }>;
  /**
   * 是否在右上角任务中心登记。
   * <p>
   * 进入分镜页时的自动复检不登记：它每次进页都会跑一次，登记会把任务中心刷满。
   * 用户主动触发的检查与补全一律登记，便于关掉弹窗后继续看进度。
   */
  registerInTaskCenter?: boolean;
}

interface StoryboardTaskStoreState {
  records: Record<string, StoryboardTaskRecord>;
  /** scope → key，界面据此订阅对应的任务 */
  activeByScope: Record<string, string>;
  upsert: (record: StoryboardTaskRecord) => void;
  patch: (key: string, patch: Partial<StoryboardTaskRecord>) => void;
  setActive: (scope: string, key: string) => void;
  clearActive: (scope: string) => void;
}

export const useStoryboardTaskStore = create<StoryboardTaskStoreState>((set) => ({
  records: {},
  activeByScope: {},
  upsert: (record) =>
    set((s) => ({ records: { ...s.records, [record.key]: record } })),
  patch: (key, patch) =>
    set((s) => {
      const current = s.records[key];
      if (!current) return s;
      return { records: { ...s.records, [key]: { ...current, ...patch } } };
    }),
  setActive: (scope, key) =>
    set((s) => ({ activeByScope: { ...s.activeByScope, [scope]: key } })),
  clearActive: (scope) =>
    set((s) => {
      if (!(scope in s.activeByScope)) return s;
      const next = { ...s.activeByScope };
      delete next[scope];
      return { activeByScope: next };
    }),
}));

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => {
    window.setTimeout(resolve, ms);
  });
}

/** 是否已结束。界面据此停止显示加载态。 */
export function isStoryboardTaskSettled(task: StoryboardTaskRecord | null): boolean {
  return task === null || task.status === "succeeded" || task.status === "failed";
}

/** 任务中心里「进行中」的说明文案：阶段 + 粗粒度进度 + 已识别镜头数。 */
function progressNote(
  kind: StoryboardTaskKind,
  stage: string | null,
  progress: number,
  draftShotCount: number | null = null,
): string {
  const fallback = kind === "autofix"
    ? "正在调用模型补全缺失项"
    : kind === "reverse"
      ? "正在解析参考视频"
      : "正在按规则检查镜头";
  const parts = [stage?.trim() || fallback];
  const percent = Math.round(progress);
  if (percent > 0 && percent < 100) parts.push(`${percent}%`);
  if (kind === "reverse" && draftShotCount && draftShotCount > 0) {
    parts.push(`已识别 ${draftShotCount} 个镜头`);
  }
  return parts.join(" · ");
}

/**
 * 把后端下发的 preview 转成任务中心「思考」块的正文。
 * <p>
 * 反推的 preview 有两种：思考阶段是「思考中：<思考正文>」，出正文后是「正在写的镜头卡片段」。
 * 思考内容去掉前缀（块标题已经写了「思考」），镜头卡片段标一下来源，避免把 JSON 当思考读。
 */
function detailOf(preview: string | null | undefined): string | null {
  const text = preview?.trim();
  if (!text) return null;
  const thinkingPrefix = "思考中：";
  if (text.startsWith(thinkingPrefix)) {
    return text.slice(thinkingPrefix.length);
  }
  return `镜头卡输出：${text}`;
}

/** 任务结束时的结论文案，替代笼统的「已完成」。 */
function resultText(record: StoryboardTaskRecord): string {
  if (record.kind === "reverse") {
    const shots = record.apply?.itemCount ?? record.reverse?.shots?.length ?? record.draftShotCount ?? 0;
    const errors = record.apply?.report?.errorCount ?? 0;
    return `反推完成：${shots} 个镜头已写入项目${errors > 0 ? `，${errors} 项待修` : ""}`;
  }
  const report = record.report;
  const head = record.kind === "autofix" ? "补全完成" : "检查完成";
  if (!report) return head;
  const blocked = report.errorCount > 0 ? `，${report.errorCount} 项阻塞` : "";
  return `${head}：${report.totalShots} 个镜头，通过 ${report.passShots} 个${blocked}，${report.warnCount} 项警告`;
}

function settle(key: string, status: "succeeded" | "failed", error?: string): void {
  const store = useStoryboardTaskStore.getState();
  const record = store.records[key];
  if (!record) return;
  store.patch(key, { status, finishedAt: Date.now(), error: error ?? "" });

  const pipeline = usePipelineStore.getState();
  const latest = useStoryboardTaskStore.getState().records[key];
  if (status === "succeeded" && latest) {
    pipeline.markSimpleTask(key, { status: "done", resultText: resultText(latest) });
  } else {
    pipeline.markSimpleTask(key, { status: "error", errorText: error ?? "任务执行失败" });
  }
}

/** 把后端状态落到前端记录，并同步任务中心里的进度文案。 */
function applyState(key: string, state: StoryboardTaskState): void {
  const store = useStoryboardTaskStore.getState();
  if (!store.records[key]) return;

  if (state.status === "succeeded") {
    store.patch(key, {
      status: "succeeded",
      stage: state.stage,
      progress: 100,
      report: state.autofix?.report ?? state.report,
      autofix: state.autofix,
      reverse: state.reverse ?? null,
      apply: state.apply ?? null,
      draftShotCount: state.reverse?.shots?.length ?? state.draftShotCount ?? null,
      error: "",
      finishedAt: Date.now(),
    });
    const latest = useStoryboardTaskStore.getState().records[key];
    usePipelineStore.getState().markSimpleTask(key, {
      status: "done",
      resultText: latest ? resultText(latest) : "任务完成",
    });
    return;
  }

  if (state.status === "failed") {
    const message = state.error?.trim() || "任务执行失败，请重试";
    store.patch(key, {
      status: "failed",
      stage: state.stage,
      report: null,
      error: message,
      finishedAt: Date.now(),
    });
    usePipelineStore.getState().markSimpleTask(key, {
      status: "error",
      errorText: message,
    });
    return;
  }

  store.patch(key, {
    status: "running",
    stage: state.stage,
    progress: state.progress,
    preview: state.preview ?? null,
    draftShotCount: state.draftShotCount ?? null,
    report: state.report,
    error: "",
  });
  const latest = useStoryboardTaskStore.getState().records[key];
  usePipelineStore.getState().updateSimpleTaskNote(
    key,
    progressNote(latest?.kind ?? "check", state.stage, state.progress, state.draftShotCount ?? null),
    // 模型的思考/正在写的镜头片段：任务中心里以可展开的「思考」块展示，
    // 只给百分比的话用户在任务中心看不到模型到底在干什么
    detailOf(state.preview),
  );
}

/** 已结束记录的保留时长。任务记录只服务本次会话，过期即可回收，避免无限增长。 */
const RECORD_TTL_MS = 10 * 60 * 1000;

function pruneSettledRecords(): void {
  const { records } = useStoryboardTaskStore.getState();
  const now = Date.now();
  const expired = Object.values(records)
    .filter((record) => record.finishedAt !== null && now - record.finishedAt > RECORD_TTL_MS)
    .map((record) => record.key);
  if (expired.length === 0) return;
  useStoryboardTaskStore.setState((s) => {
    const nextRecords = { ...s.records };
    for (const key of expired) delete nextRecords[key];
    return { records: nextRecords };
  });
}

/**
 * 提交一个检查/补全任务并在后台轮询到结束。
 * <p>
 * 轮询跑在模块级循环里而不是组件里：弹窗关闭、切换页面都不会中断，
 * 任务中心（右上角铃铛）能持续看到阶段与最终结论。
 *
 * @returns 任务结束时的记录；提交或执行失败时记录里带 `error`
 */
export async function startStoryboardTask(
  options: StartStoryboardTaskOptions,
): Promise<StoryboardTaskRecord | null> {
  const {
    scope,
    kind,
    storyboardId = null,
    projectId = null,
    label,
    submit,
    registerInTaskCenter = true,
  } = options;

  pruneSettledRecords();

  // 先在任务中心登记，提交失败也能看到一条明确的失败记录；
  // 静默任务用本地 key，任务中心里查不到时 markSimpleTask / updateSimpleTaskNote 都是空操作
  const key = registerInTaskCenter
    ? usePipelineStore.getState().addSimpleTask({
        label,
        projectId,
        initialNote: kind === "autofix"
          ? "正在提交补全任务…"
          : kind === "reverse"
            ? "正在提交反推任务…"
            : "正在提交检查任务…",
      })
    : `local:${Math.random().toString(36).slice(2, 12)}`;
  useStoryboardTaskStore.getState().upsert({
    key,
    taskId: null,
    scope,
    kind,
    storyboardId,
    status: "submitting",
    stage: null,
    progress: 0,
    preview: null,
    draftShotCount: null,
    report: null,
    autofix: null,
    reverse: null,
    apply: null,
    error: "",
    startedAt: Date.now(),
    finishedAt: null,
  });
  useStoryboardTaskStore.getState().setActive(scope, key);

  let taskId: string;
  try {
    taskId = (await submit()).taskId;
  } catch (err) {
    const message = getApiErrorMessage(err);
    settle(key, "failed", message);
    return useStoryboardTaskStore.getState().records[key] ?? null;
  }

  useStoryboardTaskStore.getState().patch(key, { taskId, status: "running" });

  const startedAt = Date.now();
  let consecutiveErrors = 0;
  while (Date.now() - startedAt < MAX_POLL_MS) {
    await sleep(POLL_INTERVAL_MS);

    let state: StoryboardTaskState;
    try {
      state = await reverseVideoApi.getTask(taskId);
      consecutiveErrors = 0;
    } catch (err) {
      consecutiveErrors += 1;
      if (consecutiveErrors >= MAX_CONSECUTIVE_POLL_ERRORS) {
        settle(key, "failed", getApiErrorMessage(err));
        return useStoryboardTaskStore.getState().records[key] ?? null;
      }
      continue;
    }

    applyState(key, state);
    if (state.status === "succeeded" || state.status === "failed") {
      return useStoryboardTaskStore.getState().records[key] ?? null;
    }
  }

  settle(key, "failed", "任务超时（超过 15 分钟），请重新发起");
  return useStoryboardTaskStore.getState().records[key] ?? null;
}

/** 关闭弹窗时解除界面订阅；后台任务继续跑，重新打开可再次挂上。 */
export function detachStoryboardTask(scope: string): void {
  useStoryboardTaskStore.getState().clearActive(scope);
}

/**
 * 把界面挂到该分镜最近一次检查/补全任务上。
 * <p>
 * 只在「仍在跑」或「刚结束」时挂接：刚结束的报告还能直接看，避免为看一眼结果
 * 再提交一次；超过时限则视为过期，调用方应重新提交。
 *
 * @param maxAgeMs 已结束记录的可挂接时长
 * @returns 是否挂接成功
 */
export function attachStoryboardTask(
  scope: string,
  storyboardId: number,
  maxAgeMs = 5 * 60 * 1000,
): boolean {
  const { records, setActive } = useStoryboardTaskStore.getState();
  const now = Date.now();
  const candidate = Object.values(records)
    .filter((record) => record.storyboardId === storyboardId)
    .filter((record) => !isStoryboardTaskSettled(record)
      || (record.finishedAt !== null && now - record.finishedAt <= maxAgeMs))
    .sort((a, b) => b.startedAt - a.startedAt)[0];
  if (!candidate) return false;
  setActive(scope, candidate.key);
  return true;
}
