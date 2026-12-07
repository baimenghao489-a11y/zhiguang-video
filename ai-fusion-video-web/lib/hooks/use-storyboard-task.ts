"use client";

import { useCallback } from "react";
import type { StoryboardTaskKind } from "@/lib/api/reference-reverse";
import {
  attachStoryboardTask,
  detachStoryboardTask,
  isStoryboardTaskSettled,
  startStoryboardTask,
  useStoryboardTaskStore,
  type StartStoryboardTaskOptions,
  type StoryboardTaskRecord,
} from "@/lib/store/storyboard-task-store";

export interface RunStoryboardTaskOptions {
  kind: StoryboardTaskKind;
  storyboardId?: number | null;
  projectId?: number | null;
  label: string;
  submit: () => Promise<{ taskId: string }>;
}

export interface UseStoryboardTaskResult {
  /** 当前 scope 关联的任务；没有进行中或刚结束的任务时为 null */
  task: StoryboardTaskRecord | null;
  /** 正在提交（尚未拿到 taskId） */
  submitting: boolean;
  /** 任务在跑：已提交且未结束 */
  running: boolean;
  /** 失败原因，可直接展示 */
  error: string;
  /**
   * 提交任务并等待结束。
   *
   * @returns 结束时的任务记录，失败或超时同样返回记录（原因在 `error` 里）
   */
  run: (options: RunStoryboardTaskOptions) => Promise<StoryboardTaskRecord | null>;
  /** 解除界面订阅。后台任务继续跑，可再次 `attach` 回来 */
  detach: () => void;
}

/**
 * 订阅分镜检查/补全任务。
 * <p>
 * 轮询本身跑在 `storyboard-task-store` 的模块级循环里，弹窗关闭不会中断任务，
 * 也不会丢失进度——重新打开弹窗或切回分镜页时用 `attach` 挂回同一任务即可。
 *
 * @param scope 订阅标识，同一标识只保留最近一条任务，如 `storyboard:12`
 */
export function useStoryboardTask(scope: string): UseStoryboardTaskResult {
  const task = useStoryboardTaskStore((state) => {
    const key = state.activeByScope[scope];
    return key ? state.records[key] ?? null : null;
  });

  const run = useCallback(
    (options: RunStoryboardTaskOptions) =>
      startStoryboardTask({ scope, ...options } as StartStoryboardTaskOptions),
    [scope],
  );

  const detach = useCallback(() => detachStoryboardTask(scope), [scope]);

  const submitting = task?.status === "submitting";
  const running = task !== null && !isStoryboardTaskSettled(task);

  return {
    task,
    submitting,
    running,
    error: task?.error ?? "",
    run,
    detach,
  };
}

export { attachStoryboardTask };
